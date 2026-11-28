package com.omnimesh.core.service

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.envelope.ContactCardData
import com.omnimesh.core.envelope.ContactCardUriCodec
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.envelope.ProtocolException
import com.omnimesh.core.routing.MeshRouter
import com.omnimesh.core.routing.OmbBundleBridge
import com.omnimesh.core.store.AppSettings
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactStore
import com.omnimesh.core.store.ContactTrustState
import com.omnimesh.core.store.MessageStore
import com.omnimesh.core.store.QueueStore
import com.omnimesh.core.store.SeenCache
import com.omnimesh.core.store.SettingsStore
import com.omnimesh.core.store.StoredContact
import com.omnimesh.core.store.StoredDeliveryStatus
import com.omnimesh.core.store.StoredMessage
import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportCategory
import com.omnimesh.core.transport.TransportId
import com.omnimesh.core.transport.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Real portable implementation of Person B's [MessagingService] contract (`A1.1`),
 * wired directly to [MeshRouter], [KeyStore], and the storage interfaces.
 */
public class CoreMessagingService(
    private val crypto: CryptoBackend,
    private val clock: OmniClock,
    private val keyStore: KeyStore,
    private val messageStore: MessageStore,
    private val queueStore: QueueStore,
    private val seenCache: SeenCache,
    private val contactStore: ContactStore,
    private val settingsStore: SettingsStore,
    private val transports: List<Transport>,
    private val scope: CoroutineScope,
    private val storageFileWiper: suspend () -> Unit = {},
    private val initialDisplayName: String = "OmniMesh User",
) : MessagingService {
    public val router: MeshRouter =
        MeshRouter(
            crypto = crypto,
            clock = clock,
            keyStore = keyStore,
            messageStore = messageStore,
            queueStore = queueStore,
            seenCache = seenCache,
            contactStore = contactStore,
            settingsStore = settingsStore,
            transports = transports,
        )

    public val bundleBridge: OmbBundleBridge =
        OmbBundleBridge(
            crypto = crypto,
            clock = clock,
            keyStore = keyStore,
            queueStore = queueStore,
            router = router,
        )

    private var displayName: String = initialDisplayName
    private val activeJobs = mutableListOf<Job>()
    private var started = false

    private val _localIdentity = MutableStateFlow<IdentitySummary?>(null)
    override val localIdentity: StateFlow<IdentitySummary?> = _localIdentity.asStateFlow()

    private val _conversations = MutableStateFlow<List<ConversationSummary>>(emptyList())
    override val conversations: StateFlow<List<ConversationSummary>> = _conversations.asStateFlow()

    private val _contacts = MutableStateFlow<List<ContactRecord>>(emptyList())
    override val contacts: StateFlow<List<ContactRecord>> = _contacts.asStateFlow()

    private val _messageRequests = MutableStateFlow<List<ContactRecord>>(emptyList())
    override val messageRequests: StateFlow<List<ContactRecord>> = _messageRequests.asStateFlow()

    private val _meshStatus = MutableStateFlow(MeshStatus())
    override val meshStatus: StateFlow<MeshStatus> = _meshStatus.asStateFlow()

    private val _internetConsent = MutableStateFlow(InternetConsentState())
    override val internetConsent: StateFlow<InternetConsentState> = _internetConsent.asStateFlow()

    private val _wipeState = MutableStateFlow<WipeState>(WipeState.Idle)
    override val wipeState: StateFlow<WipeState> = _wipeState.asStateFlow()

    override suspend fun start(): ServiceResult<Unit> {
        if (started) return ServiceResult.Success(Unit)
        _wipeState.value = WipeState.Idle
        settingsStore.getSettings().localDisplayName?.takeIf { it.isNotBlank() }?.let { savedName ->
            displayName = savedName
        }
        refreshLocalIdentity()
        router.runRestartRecovery()
        attachObservers()

        val settings = settingsStore.getSettings()
        for (transport in transports) {
            if (transport.category == TransportCategory.INTERNET) {
                if (settings.internetMode != InternetMode.OFF) {
                    router.syncNostrConfiguration()
                    transport.start()
                }
            } else {
                transport.start()
            }
        }
        started = true
        router.processDueQueue()
        return ServiceResult.Success(Unit)
    }

    override suspend fun stop(): ServiceResult<Unit> {
        started = false
        val jobs = activeJobs.toList()
        activeJobs.clear()
        jobs.forEach { it.cancelAndJoin() }
        for (transport in transports) {
            transport.stop()
        }
        return ServiceResult.Success(Unit)
    }

    override suspend fun setDisplayName(displayName: String): ServiceResult<IdentitySummary> {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > 64) {
            return ServiceResult.Failure(ServiceError.InvalidInput("Display name must be 1..64 UTF-8 bytes"))
        }
        this.displayName = trimmed
        settingsStore.updateDisplayName(trimmed)
        val summary = refreshLocalIdentity()
        return ServiceResult.Success(summary)
    }

    override suspend fun importContactCard(cardPayload: String): ServiceResult<ContactRecord> =
        try {
            val card = ContactCardUriCodec.decodeAndValidateUri(crypto, cardPayload)
            upsertParsedContact(card.displayName, card.ed25519Pk, card.x25519Pk, card.keyId)
        } catch (e: IllegalArgumentException) {
            ServiceResult.Failure(ServiceError.InvalidInput(e.message ?: "Invalid contact card"))
        } catch (e: ProtocolException) {
            ServiceResult.Failure(ServiceError.InvalidInput(e.message ?: "Malformed contact card"))
        }

    override suspend fun addContactManually(
        displayName: String,
        ed25519PublicKeyHex: String,
        x25519PublicKeyHex: String,
    ): ServiceResult<ContactRecord> {
        val trimmedName = displayName.trim()
        val edPk = parseHexBytes(ed25519PublicKeyHex.trim())
        val xPk = parseHexBytes(x25519PublicKeyHex.trim())
        val validName = trimmedName.isNotEmpty() && trimmedName.toByteArray(Charsets.UTF_8).size <= 64
        val validKeys =
            edPk != null &&
                xPk != null &&
                edPk.size == 32 &&
                xPk.size == 32 &&
                !ProtocolCrypto.isAllZero(xPk.toByteArray())
        return when {
            !validName -> ServiceResult.Failure(ServiceError.InvalidInput("Display name must be 1..64 UTF-8 bytes"))
            !validKeys -> ServiceResult.Failure(ServiceError.InvalidInput("Public keys must be non-zero 32-byte hex"))
            else -> {
                val ed = requireNotNull(edPk)
                val x = requireNotNull(xPk)
                val keyId = ProtocolCrypto.deriveKeyId(crypto, ed.toByteArray(), x.toByteArray())
                upsertParsedContact(trimmedName, ed, x, keyId)
            }
        }
    }

    private suspend fun upsertParsedContact(
        name: String,
        edPk: Bytes,
        xPk: Bytes,
        keyId: Bytes,
    ): ServiceResult<ContactRecord> {
        val nowWall = clock.nowWallMs()
        val fp = ProtocolCrypto.deriveFingerprint(crypto, edPk.toByteArray(), xPk.toByteArray())
        val existing = contactStore.getByEd25519Pk(edPk)
        val stored =
            if (existing != null && (existing.x25519Pk != xPk || existing.keyId != keyId)) {
                existing.copy(
                    displayName = name,
                    x25519Pk = xPk,
                    previousKeyId = existing.keyId,
                    keyId = keyId,
                    fingerprint = fp,
                    trustState = ContactTrustState.KEY_CHANGED,
                    verifiedAtMs = null,
                )
            } else {
                StoredContact(
                    ed25519Pk = edPk,
                    x25519Pk = xPk,
                    keyId = keyId,
                    displayName = name,
                    trustState = existing?.trustState ?: ContactTrustState.UNVERIFIED,
                    fingerprint = fp,
                    addedAtMs = existing?.addedAtMs ?: nowWall,
                    verifiedAtMs = existing?.verifiedAtMs,
                    previousKeyId = existing?.previousKeyId,
                )
            }
        contactStore.upsertContact(stored)
        return ServiceResult.Success(stored.toContactRecord())
    }

    private suspend fun <T> withContact(
        contactId: ContactId,
        block: suspend (StoredContact) -> ServiceResult<T>,
    ): ServiceResult<T> {
        if (_wipeState.value is WipeState.Completed) {
            return ServiceResult.Failure(ServiceError.ServiceWiped)
        }
        val pk = parseContactId(contactId)
        val existing = if (pk != null) contactStore.getByEd25519Pk(pk) else null
        return if (existing == null) {
            ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
        } else {
            block(existing)
        }
    }

    override suspend fun markContactVerified(
        contactId: ContactId,
        confirmedFingerprint: String,
    ): ServiceResult<ContactRecord> =
        withContact(contactId) { existing ->
            val expectedNorm = ProtocolCrypto.normalizeFingerprint(existing.fingerprint)
            val actualNorm = ProtocolCrypto.normalizeFingerprint(confirmedFingerprint)
            if (!crypto.constantTimeEquals(expectedNorm.toByteArray(), actualNorm.toByteArray())) {
                ServiceResult.Failure(ServiceError.FingerprintMismatch(contactId))
            } else {
                contactStore.markVerified(existing.ed25519Pk, clock.nowWallMs())
                val updated = contactStore.getByEd25519Pk(existing.ed25519Pk) ?: existing
                ServiceResult.Success(updated.toContactRecord())
            }
        }

    override suspend fun acknowledgeKeyChange(
        contactId: ContactId,
        acceptNewKey: Boolean,
    ): ServiceResult<ContactRecord> =
        withContact(contactId) { existing ->
            val next =
                if (acceptNewKey) {
                    existing.copy(trustState = ContactTrustState.UNVERIFIED, verifiedAtMs = null)
                } else {
                    existing.copy(trustState = ContactTrustState.BLOCKED, verifiedAtMs = null)
                }
            contactStore.upsertContact(next)
            ServiceResult.Success(next.toContactRecord())
        }

    override suspend fun acceptMessageRequest(contactId: ContactId): ServiceResult<ContactRecord> =
        withContact(contactId) { existing ->
            contactStore.acceptRequest(existing.ed25519Pk, existing.displayName)
            val updated = contactStore.getByEd25519Pk(existing.ed25519Pk) ?: existing
            ServiceResult.Success(updated.toContactRecord())
        }

    override suspend fun blockContact(contactId: ContactId): ServiceResult<Unit> =
        withContact(contactId) { existing ->
            contactStore.setBlocked(existing.ed25519Pk, blocked = true)
            ServiceResult.Success(Unit)
        }

    override suspend fun unblockContact(contactId: ContactId): ServiceResult<Unit> =
        withContact(contactId) { existing ->
            contactStore.setBlocked(existing.ed25519Pk, blocked = false)
            ServiceResult.Success(Unit)
        }

    override fun observeMessages(contactId: ContactId): Flow<List<ChatMessage>> {
        val pk = parseContactId(contactId) ?: return MutableStateFlow(emptyList())
        return combine(
            messageStore.observeConversation(pk),
            _internetConsent,
            _meshStatus,
        ) { msgs, consent, status ->
            msgs.map { it.toChatMessage(consent.mode, status.blePeerCount > 0) }
        }
    }

    override suspend fun sendMessage(
        contactId: ContactId,
        body: String,
    ): ServiceResult<ChatMessage> =
        when (val validated = validateSendTarget(contactId, body)) {
            is ServiceResult.Failure -> validated
            is ServiceResult.Success -> {
                val stored = router.enqueueAndSendChat(validated.value, body)
                val consent = _internetConsent.value
                ServiceResult.Success(stored.toChatMessage(consent.mode, _meshStatus.value.blePeerCount > 0))
            }
        }

    private suspend fun validateSendTarget(
        contactId: ContactId,
        body: String,
    ): ServiceResult<StoredContact> {
        if (_wipeState.value is WipeState.Completed) {
            return ServiceResult.Failure(ServiceError.ServiceWiped)
        }
        val utf8Len = body.toByteArray(Charsets.UTF_8).size
        val pk = parseContactId(contactId)
        val contact = if (pk != null) contactStore.getByEd25519Pk(pk) else null
        return when {
            body.isBlank() -> ServiceResult.Failure(ServiceError.InvalidInput("Message body must not be blank"))
            utf8Len > ProtocolConstants.MAX_CHAT_TEXT_BYTES ->
                ServiceResult.Failure(ServiceError.MessageTooLarge(utf8Len, ProtocolConstants.MAX_CHAT_TEXT_BYTES))

            contact == null -> ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
            contact.trustState == ContactTrustState.BLOCKED ->
                ServiceResult.Failure(ServiceError.ContactBlocked(contactId))

            else -> ServiceResult.Success(contact)
        }
    }

    override suspend fun retryMessage(messageId: MessageId): ServiceResult<Unit> {
        val idBytes = parseHexBytes(messageId.value)
        val existing = if (idBytes != null) messageStore.getMessage(idBytes) else null
        return if (existing == null) {
            ServiceResult.Failure(ServiceError.MessageNotFound(messageId))
        } else {
            queueStore.triggerImmediateRetryForPending(clock.nowWallMs())
            router.processDueQueue()
            ServiceResult.Success(Unit)
        }
    }

    override suspend fun markConversationRead(contactId: ContactId): ServiceResult<Unit> {
        val pk = parseContactId(contactId) ?: return ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
        messageStore.markConversationRead(pk)
        return ServiceResult.Success(Unit)
    }

    override suspend fun clearConversation(contactId: ContactId): ServiceResult<Unit> {
        val pk = parseContactId(contactId) ?: return ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
        contactStore.getByEd25519Pk(pk)?.let { contact ->
            queueStore.deleteOwnEntriesForRecipient(contact.x25519Pk)
        }
        messageStore.clearConversation(pk)
        return ServiceResult.Success(Unit)
    }

    override suspend fun clearAllChatHistory(): ServiceResult<Unit> {
        queueStore.deleteAllOwnEntries()
        messageStore.clearAllMessages()
        return ServiceResult.Success(Unit)
    }

    override suspend fun setInternetMode(
        mode: InternetMode,
        acknowledgedFirstUseDisclosure: Boolean,
        acknowledgedBridgeDisclosure: Boolean,
        autoOffDurationMillis: Long?,
    ): ServiceResult<InternetConsentState> {
        val current = settingsStore.getSettings()
        val disclosureErr =
            checkAndPersistDisclosures(
                mode = mode,
                current = current,
                acknowledgedFirstUseDisclosure = acknowledgedFirstUseDisclosure,
                acknowledgedBridgeDisclosure = acknowledgedBridgeDisclosure,
            )
        if (disclosureErr != null) {
            return ServiceResult.Failure(disclosureErr)
        }

        val autoOffAt = computeAutoOffEpoch(mode, autoOffDurationMillis)
        applyInternetModeTransition(mode, autoOffAt)

        val updated = settingsStore.getSettings().toConsentState(isShuttingDown = false)
        _internetConsent.value = updated
        return ServiceResult.Success(updated)
    }

    private suspend fun checkAndPersistDisclosures(
        mode: InternetMode,
        current: AppSettings,
        acknowledgedFirstUseDisclosure: Boolean,
        acknowledgedBridgeDisclosure: Boolean,
    ): ServiceError? {
        val needsFirstUse =
            mode != InternetMode.OFF && !current.internetDisclosureAccepted && !acknowledgedFirstUseDisclosure
        val needsBridge = mode == InternetMode.BRIDGE && !current.bridgeOptInAccepted && !acknowledgedBridgeDisclosure
        return when {
            needsFirstUse -> ServiceError.DisclosureRequired(DisclosureType.INTERNET_FIRST_USE)
            needsBridge -> ServiceError.DisclosureRequired(DisclosureType.BRIDGE_OPT_IN)
            else -> {
                if (mode != InternetMode.OFF && acknowledgedFirstUseDisclosure) {
                    settingsStore.markInternetDisclosureAccepted()
                }
                if (mode == InternetMode.BRIDGE && acknowledgedBridgeDisclosure) {
                    settingsStore.markBridgeOptInAccepted()
                }
                null
            }
        }
    }

    private fun computeAutoOffEpoch(
        mode: InternetMode,
        autoOffDurationMillis: Long?,
    ): Long? =
        if (mode == InternetMode.OFF || autoOffDurationMillis == null || autoOffDurationMillis <= 0L) {
            null
        } else {
            clock.nowWallMs() + autoOffDurationMillis
        }

    private suspend fun applyInternetModeTransition(
        mode: InternetMode,
        autoOffAt: Long?,
    ) {
        val internetTransports = transports.filter { it.category == TransportCategory.INTERNET }
        if (mode == InternetMode.OFF) {
            _internetConsent.value = _internetConsent.value.copy(isShuttingDown = true)
            settingsStore.updateInternetMode(InternetMode.OFF, autoOffAtEpochMillis = null)
            router.syncNostrConfiguration()
            internetTransports.forEach { it.stop() }
        } else {
            settingsStore.updateInternetMode(mode, autoOffAtEpochMillis = autoOffAt)
            router.syncNostrConfiguration()
            internetTransports.forEach { it.start() }
            router.processDueQueue()
        }
    }

    override suspend fun disableInternetImmediately(): ServiceResult<Unit> {
        setInternetMode(InternetMode.OFF)
        return ServiceResult.Success(Unit)
    }

    override suspend fun updateNostrRelays(relayUrls: List<String>): ServiceResult<List<String>> {
        val cleaned = relayUrls.map { it.trim() }
        for (url in cleaned) {
            if (!url.startsWith("wss://") || url.length <= 6 || url.any { it.isWhitespace() }) {
                return ServiceResult.Failure(ServiceError.InvalidRelayUrl(url))
            }
        }
        settingsStore.updateNostrRelays(cleaned)
        if (settingsStore.getSettings().internetMode != InternetMode.OFF) {
            router.syncNostrConfiguration()
        }
        return ServiceResult.Success(cleaned)
    }

    // Panic wipe boundary must surface any keystore/filesystem/transport error via WipeState.Failed.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun requestPanicWipe(): ServiceResult<Unit> {
        _wipeState.value = WipeState.Wiping
        return try {
            // Step 1: Immediately halt all transports & internet sockets
            stop()
            // Step 2: KEY-FIRST cryptographic destruction BEFORE file cleanup
            keyStore.destroyAllKeys()
            // Step 3: Remove encrypted database/storage files and reset state
            storageFileWiper()
            _localIdentity.value = null
            _contacts.value = emptyList()
            _messageRequests.value = emptyList()
            _conversations.value = emptyList()
            _internetConsent.value = InternetConsentState(mode = InternetMode.OFF)
            _wipeState.value = WipeState.Completed
            ServiceResult.Success(Unit)
        } catch (e: Exception) {
            _wipeState.value = WipeState.Failed(e.message ?: "Panic wipe failed")
            ServiceResult.Failure(ServiceError.StorageFailure(e.message ?: "Panic wipe failed"))
        }
    }

    private suspend fun refreshLocalIdentity(): IdentitySummary {
        val pub = keyStore.getOrCreateIdentity()
        val fp =
            ProtocolCrypto.deriveFingerprint(
                crypto,
                pub.ed25519PublicKey.toByteArray(),
                pub.x25519PublicKey.toByteArray(),
            )
        val card =
            ContactCardData(
                cardVersion = 1,
                displayName = displayName,
                ed25519Pk = pub.ed25519PublicKey,
                x25519Pk = pub.x25519PublicKey,
                keyId = pub.keyId,
            )
        val summary =
            IdentitySummary(
                displayName = displayName,
                ed25519PublicKeyHex = pub.ed25519PublicKey.toHexLower(),
                x25519PublicKeyHex = pub.x25519PublicKey.toHexLower(),
                keyId = pub.keyId.toHexLower(),
                fingerprint = fp,
                contactCardPayload = ContactCardUriCodec.encodeUri(card),
            )
        _localIdentity.value = summary
        return summary
    }

    private fun attachObservers() {
        activeJobs.add(
            scope.launch {
                contactStore.observeContacts().collect { list ->
                    _contacts.value = list.map { it.toContactRecord() }
                }
            },
        )
        activeJobs.add(
            scope.launch {
                contactStore.observeRequests().collect { list ->
                    _messageRequests.value = list.map { it.toContactRecord() }
                }
            },
        )
        activeJobs.add(
            scope.launch {
                settingsStore.observeSettings().collect { settings ->
                    _internetConsent.value = settings.toConsentState(isShuttingDown = false)
                }
            },
        )
        activeJobs.add(
            scope.launch {
                combine(
                    contactStore.observeContacts(),
                    messageStore.observeConversationsSummary(),
                    messageStore.observeUnreadCounts(),
                    messageStore.observePendingCountsByPeer(),
                ) { allContacts, latestMsgs, unreads, pendings ->
                    val latestByPeer = latestMsgs.associateBy { it.conversationPeerEd25519Pk }
                    allContacts
                        .filter { it.trustState != ContactTrustState.BLOCKED }
                        .map { contact ->
                            val latest = latestByPeer[contact.ed25519Pk]
                            ConversationSummary(
                                contact = contact.toContactRecord(),
                                lastMessagePreview = latest?.text,
                                lastActivityEpochMillis = latest?.timestamps?.createdAtMs,
                                unreadCount = unreads[contact.ed25519Pk] ?: 0,
                                pendingOutboundCount = pendings[contact.ed25519Pk] ?: 0,
                            )
                        }.sortedByDescending { it.lastActivityEpochMillis ?: 0L }
                }.collect { _conversations.value = it }
            },
        )
        for (transport in transports) {
            activeJobs.add(
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    transport.inboundFrames.collect { inbound ->
                        router.onInboundFrame(inbound)
                    }
                },
            )
            activeJobs.add(
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    transport.connectedPeers.collect { peers ->
                        refreshMeshStatus()
                        if (peers.isNotEmpty()) {
                            queueStore.triggerImmediateRetryForPending(clock.nowWallMs())
                            router.processDueQueue()
                        }
                    }
                },
            )
            activeJobs.add(
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    transport.isAvailable.collect { available ->
                        refreshMeshStatus()
                        if (available) {
                            queueStore.triggerImmediateRetryForPending(clock.nowWallMs())
                            router.processDueQueue()
                        }
                    }
                },
            )
        }
        activeJobs.add(
            scope.launch {
                queueStore.observePendingOwnCount().collect {
                    refreshMeshStatus(pendingOverride = it)
                }
            },
        )
    }

    private fun refreshMeshStatus(pendingOverride: Int? = null) {
        val statuses =
            transports.map { t ->
                val availability =
                    when (t.state.value) {
                        TransportState.STOPPED, TransportState.STOPPING -> TransportAvailability.DISABLED
                        TransportState.STARTING -> TransportAvailability.STARTING
                        TransportState.ERROR -> TransportAvailability.ERROR
                        TransportState.RUNNING ->
                            if (t.isAvailable.value) TransportAvailability.ACTIVE else TransportAvailability.UNAVAILABLE
                    }
                TransportStatus(
                    transport = t.id.kind,
                    availability = availability,
                    activePeerCount = t.connectedPeers.value.size,
                )
            }
        val blePeers = transports.filter { it.id == TransportId.BLE }.sumOf { it.connectedPeers.value.size }
        val relayPeers =
            transports
                .filter { it.id == TransportId.INTERNET_NOSTR }
                .sumOf { it.connectedPeers.value.size }
        _meshStatus.value =
            MeshStatus(
                transports = statuses,
                blePeerCount = blePeers,
                connectedRelayCount = relayPeers,
                queuedOutboundCount = pendingOverride ?: _meshStatus.value.queuedOutboundCount,
                isForegroundServiceRequired = started,
            )
    }

    private fun parseHexBytes(hex: String): Bytes? =
        try {
            Bytes.fromHex(hex)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun parseContactId(contactId: ContactId): Bytes? = parseHexBytes(contactId.value)?.takeIf { it.size == 32 }
}

private fun AppSettings.toConsentState(isShuttingDown: Boolean): InternetConsentState =
    InternetConsentState(
        mode = internetMode,
        hasAcknowledgedFirstUseDisclosure = internetDisclosureAccepted,
        hasAcknowledgedBridgeDisclosure = bridgeOptInAccepted,
        autoOffAtEpochMillis = autoOffAtEpochMillis,
        configuredRelays = nostrRelayUrls,
        isShuttingDown = isShuttingDown,
    )

private fun StoredContact.toContactRecord(): ContactRecord {
    val (verification, relation) =
        when (trustState) {
            ContactTrustState.UNKNOWN_REQUEST -> VerificationStatus.UNVERIFIED to ContactRelation.MESSAGE_REQUEST
            ContactTrustState.UNVERIFIED -> VerificationStatus.UNVERIFIED to ContactRelation.CONTACT
            ContactTrustState.VERIFIED -> VerificationStatus.VERIFIED to ContactRelation.CONTACT
            ContactTrustState.KEY_CHANGED -> VerificationStatus.KEY_CHANGED to ContactRelation.CONTACT
            ContactTrustState.BLOCKED -> VerificationStatus.UNVERIFIED to ContactRelation.BLOCKED
        }
    return ContactRecord(
        id = ContactId(ed25519Pk.toHexLower()),
        displayName = displayName,
        ed25519PublicKeyHex = ed25519Pk.toHexLower(),
        x25519PublicKeyHex = x25519Pk.toHexLower(),
        keyId = keyId.toHexLower(),
        fingerprint = fingerprint,
        verificationStatus = verification,
        relation = relation,
        previousKeyId = previousKeyId?.toHexLower(),
        addedAtEpochMillis = addedAtMs,
        verifiedAtEpochMillis = verifiedAtMs,
    )
}

private fun StoredMessage.toChatMessage(
    internetMode: InternetMode,
    hasLocalPeer: Boolean,
): ChatMessage {
    val primaryTransport = transportsUsed.firstOrNull() ?: TransportKind.UNKNOWN
    val state =
        when (deliveryStatus) {
            StoredDeliveryStatus.QUEUED ->
                if (direction == MessageDirection.OUTBOUND && internetMode == InternetMode.OFF && !hasLocalPeer) {
                    DeliveryState.WaitingInternetOff
                } else {
                    DeliveryState.Queued
                }

            StoredDeliveryStatus.SENT -> DeliveryState.Sent(primaryTransport, timestamps.savedAtMs)
            StoredDeliveryStatus.SENT_UNCONFIRMED ->
                DeliveryState.SentUnconfirmed(
                    primaryTransport,
                    timestamps.savedAtMs,
                )

            StoredDeliveryStatus.DELIVERED_CONFIRMED ->
                DeliveryState.Delivered(
                    primaryTransport,
                    timestamps.savedAtMs,
                )

            StoredDeliveryStatus.EXPIRED -> DeliveryState.Expired(timestamps.expiresAtMs)
        }
    return ChatMessage(
        id = MessageId(msgId.toHexLower()),
        contactId = ContactId(conversationPeerEd25519Pk.toHexLower()),
        direction = direction,
        body = text,
        createdAtEpochMillis = timestamps.createdAtMs,
        expiresAtEpochMillis = timestamps.expiresAtMs,
        deliveryState = state,
        transportsUsed = transportsUsed,
    )
}
