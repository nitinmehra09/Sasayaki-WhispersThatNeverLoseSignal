package com.omnimesh.app.fake

import com.omnimesh.core.service.ChatMessage
import com.omnimesh.core.service.ContactId
import com.omnimesh.core.service.ContactRecord
import com.omnimesh.core.service.ContactRelation
import com.omnimesh.core.service.ConversationSummary
import com.omnimesh.core.service.DeliveryState
import com.omnimesh.core.service.DisclosureType
import com.omnimesh.core.service.IdentitySummary
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MeshStatus
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.service.MessageId
import com.omnimesh.core.service.MessagingService
import com.omnimesh.core.service.MessagingServiceContractRules
import com.omnimesh.core.service.ServiceError
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.service.TransportAvailability
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.service.TransportStatus
import com.omnimesh.core.service.VerificationStatus
import com.omnimesh.core.service.WipeState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-memory fake implementation of [MessagingService] for Person B's UI and lifecycle work
 * (`B1.1` / `B1.4` UI shell).
 */
public class FakeMessagingService(
    private val clockMs: () -> Long = System::currentTimeMillis,
    seedDemoData: Boolean = true,
) : MessagingService {
    private val mutex = Mutex()
    private val messageCounter = AtomicInteger(1)
    private val keyGenerationCounter = AtomicInteger(1)

    private var started: Boolean = false
    private var simulatedBlePeers: Int = if (seedDemoData) 2 else 0
    private val unreadCounts = LinkedHashMap<ContactId, Int>()
    private val contactMap = LinkedHashMap<ContactId, ContactRecord>()
    private val messagesByContact = MutableStateFlow<Map<ContactId, List<ChatMessage>>>(emptyMap())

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

    private val _internetConsent =
        MutableStateFlow(
            InternetConsentState(
                mode = InternetMode.OFF,
                configuredRelays = MessagingServiceContractRules.DEFAULT_SEED_NOSTR_RELAYS,
            ),
        )
    override val internetConsent: StateFlow<InternetConsentState> = _internetConsent.asStateFlow()

    private val _wipeState = MutableStateFlow<WipeState>(WipeState.Idle)
    override val wipeState: StateFlow<WipeState> = _wipeState.asStateFlow()

    init {
        _localIdentity.value =
            FakeIdentityCodec.createIdentitySummary("Local Phone", keyGenerationCounter.getAndIncrement())
        if (seedDemoData) {
            seedInitialDemoState()
        }
        rebuildSnapshots()
    }

    override suspend fun start(): ServiceResult<Unit> =
        mutex.withLock {
            if (_wipeState.value == WipeState.Completed || _localIdentity.value == null) {
                _localIdentity.value =
                    FakeIdentityCodec.createIdentitySummary("Local Phone", keyGenerationCounter.getAndIncrement())
                _wipeState.value = WipeState.Idle
            }
            started = true
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    override suspend fun stop(): ServiceResult<Unit> =
        mutex.withLock {
            started = false
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    override suspend fun setDisplayName(displayName: String): ServiceResult<IdentitySummary> =
        mutex.withLock {
            val current = _localIdentity.value
            val trimmed = displayName.trim()
            when {
                current == null -> ServiceResult.Failure(ServiceError.ServiceWiped)
                !MessagingServiceContractRules.isValidDisplayName(trimmed) ->
                    ServiceResult.Failure(ServiceError.InvalidInput("Display name must be 1..64 UTF-8 bytes"))
                else -> {
                    val updated =
                        current.copy(
                            displayName = trimmed,
                            contactCardPayload =
                                FakeIdentityCodec.encodeContactCardPayload(
                                    displayName = trimmed,
                                    ed25519Hex = current.ed25519PublicKeyHex,
                                    x25519Hex = current.x25519PublicKeyHex,
                                    keyIdHex = current.keyId,
                                ),
                        )
                    _localIdentity.value = updated
                    ServiceResult.Success(updated)
                }
            }
        }

    override suspend fun importContactCard(cardPayload: String): ServiceResult<ContactRecord> =
        mutex.withLock {
            if (_localIdentity.value == null) return ServiceResult.Failure(ServiceError.ServiceWiped)
            val parsed =
                FakeIdentityCodec.parseContactCardPayload(cardPayload)
                    ?: return ServiceResult.Failure(ServiceError.InvalidInput("Invalid omnimesh://c/v1/ contact card"))
            val record = upsertContactLocked(parsed.displayName, parsed.ed25519Hex, parsed.x25519Hex)
            rebuildSnapshots()
            ServiceResult.Success(record)
        }

    override suspend fun addContactManually(
        displayName: String,
        ed25519PublicKeyHex: String,
        x25519PublicKeyHex: String,
    ): ServiceResult<ContactRecord> =
        mutex.withLock {
            val edHex = ed25519PublicKeyHex.trim().lowercase()
            val xHex = x25519PublicKeyHex.trim().lowercase()
            val validKeys =
                MessagingServiceContractRules.isLowerHexOfLength(
                    edHex,
                    MessagingServiceContractRules.PUBLIC_KEY_HEX_LENGTH,
                ) &&
                    MessagingServiceContractRules.isLowerHexOfLength(
                        xHex,
                        MessagingServiceContractRules.PUBLIC_KEY_HEX_LENGTH,
                    )
            when {
                _localIdentity.value == null -> ServiceResult.Failure(ServiceError.ServiceWiped)
                !MessagingServiceContractRules.isValidDisplayName(displayName) ->
                    ServiceResult.Failure(ServiceError.InvalidInput("Display name must be 1..64 UTF-8 bytes"))
                !validKeys ->
                    ServiceResult.Failure(ServiceError.InvalidInput("Public keys must be 64-character hex strings"))
                else -> {
                    val record = upsertContactLocked(displayName.trim(), edHex, xHex)
                    rebuildSnapshots()
                    ServiceResult.Success(record)
                }
            }
        }

    override suspend fun markContactVerified(
        contactId: ContactId,
        confirmedFingerprint: String,
    ): ServiceResult<ContactRecord> =
        mutex.withLock {
            val contact =
                contactMap[contactId] ?: return ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
            return if (!MessagingServiceContractRules.fingerprintsMatch(contact.fingerprint, confirmedFingerprint)) {
                ServiceResult.Failure(ServiceError.FingerprintMismatch(contactId))
            } else {
                val verified =
                    contact.copy(
                        verificationStatus = VerificationStatus.VERIFIED,
                        previousKeyId = null,
                        verifiedAtEpochMillis = clockMs(),
                    )
                contactMap[contactId] = verified
                rebuildSnapshots()
                ServiceResult.Success(verified)
            }
        }

    override suspend fun acknowledgeKeyChange(
        contactId: ContactId,
        acceptNewKey: Boolean,
    ): ServiceResult<ContactRecord> =
        mutex.withLock {
            val contact =
                contactMap[contactId] ?: return ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
            val updated =
                if (acceptNewKey) {
                    contact.copy(
                        verificationStatus = VerificationStatus.UNVERIFIED,
                        previousKeyId = null,
                        verifiedAtEpochMillis = null,
                    )
                } else {
                    contact.copy(relation = ContactRelation.BLOCKED)
                }
            contactMap[contactId] = updated
            rebuildSnapshots()
            ServiceResult.Success(updated)
        }

    override suspend fun acceptMessageRequest(contactId: ContactId): ServiceResult<ContactRecord> =
        mutex.withLock {
            val contact =
                contactMap[contactId] ?: return ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
            val accepted =
                contact.copy(
                    relation = ContactRelation.CONTACT,
                    verificationStatus = VerificationStatus.UNVERIFIED,
                )
            contactMap[contactId] = accepted
            rebuildSnapshots()
            ServiceResult.Success(accepted)
        }

    override suspend fun blockContact(contactId: ContactId): ServiceResult<Unit> =
        mutex.withLock {
            val contact =
                contactMap[contactId] ?: return ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
            contactMap[contactId] = contact.copy(relation = ContactRelation.BLOCKED)
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    override suspend fun unblockContact(contactId: ContactId): ServiceResult<Unit> =
        mutex.withLock {
            val contact =
                contactMap[contactId] ?: return ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
            contactMap[contactId] = contact.copy(relation = ContactRelation.CONTACT)
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    override fun observeMessages(contactId: ContactId): Flow<List<ChatMessage>> =
        messagesByContact.map { all -> all[contactId].orEmpty() }

    override suspend fun sendMessage(
        contactId: ContactId,
        body: String,
    ): ServiceResult<ChatMessage> =
        mutex.withLock {
            val validationFailure = validateSendTarget(contactId, body)
            if (validationFailure != null) return validationFailure

            val now = clockMs()
            val message =
                ChatMessage(
                    id = nextMessageId(),
                    contactId = contactId,
                    direction = MessageDirection.OUTBOUND,
                    body = body,
                    createdAtEpochMillis = now,
                    expiresAtEpochMillis = now + DEFAULT_EXPIRY_MS,
                    deliveryState = computePendingStateForCurrentRoutes(),
                    transportsUsed = emptySet(),
                )
            appendMessageLocked(contactId, message)
            rebuildSnapshots()
            ServiceResult.Success(message)
        }

    override suspend fun retryMessage(messageId: MessageId): ServiceResult<Unit> =
        mutex.withLock {
            val targetContact =
                findMessageOwnerLocked(messageId)
                    ?: return ServiceResult.Failure(ServiceError.MessageNotFound(messageId))
            val updatedList =
                messagesByContact.value[targetContact].orEmpty().map { msg ->
                    if (msg.id == messageId && msg.deliveryState !is DeliveryState.Delivered) {
                        msg.copy(deliveryState = computePendingStateForCurrentRoutes())
                    } else {
                        msg
                    }
                }
            messagesByContact.value = messagesByContact.value + (targetContact to updatedList)
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    override suspend fun markConversationRead(contactId: ContactId): ServiceResult<Unit> =
        mutex.withLock {
            unreadCounts[contactId] = 0
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    override suspend fun setInternetMode(
        mode: InternetMode,
        acknowledgedFirstUseDisclosure: Boolean,
        acknowledgedBridgeDisclosure: Boolean,
        autoOffDurationMillis: Long?,
    ): ServiceResult<InternetConsentState> =
        mutex.withLock {
            val current = _internetConsent.value
            val hasFirstUse = current.hasAcknowledgedFirstUseDisclosure || acknowledgedFirstUseDisclosure
            val hasBridge = current.hasAcknowledgedBridgeDisclosure || acknowledgedBridgeDisclosure
            when {
                mode != InternetMode.OFF && !hasFirstUse ->
                    ServiceResult.Failure(ServiceError.DisclosureRequired(DisclosureType.INTERNET_FIRST_USE))
                mode == InternetMode.BRIDGE && !hasBridge ->
                    ServiceResult.Failure(ServiceError.DisclosureRequired(DisclosureType.BRIDGE_OPT_IN))
                else -> {
                    val autoOffAt =
                        if (mode != InternetMode.OFF && autoOffDurationMillis != null && autoOffDurationMillis > 0L) {
                            clockMs() + autoOffDurationMillis
                        } else {
                            null
                        }
                    val updated =
                        current.copy(
                            mode = mode,
                            hasAcknowledgedFirstUseDisclosure = hasFirstUse,
                            hasAcknowledgedBridgeDisclosure = hasBridge,
                            autoOffAtEpochMillis = autoOffAt,
                            isShuttingDown = false,
                        )
                    _internetConsent.value = updated
                    reconcilePendingMessageStatesLocked()
                    rebuildSnapshots()
                    ServiceResult.Success(updated)
                }
            }
        }

    override suspend fun disableInternetImmediately(): ServiceResult<Unit> =
        when (val result = setInternetMode(InternetMode.OFF)) {
            is ServiceResult.Success -> ServiceResult.Success(Unit)
            is ServiceResult.Failure -> result
        }

    override suspend fun updateNostrRelays(relayUrls: List<String>): ServiceResult<List<String>> =
        mutex.withLock {
            val cleaned = relayUrls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val invalid = cleaned.firstOrNull { !MessagingServiceContractRules.isValidNostrRelayUrl(it) }
            return if (invalid != null) {
                ServiceResult.Failure(ServiceError.InvalidRelayUrl(invalid))
            } else {
                _internetConsent.value = _internetConsent.value.copy(configuredRelays = cleaned)
                rebuildSnapshots()
                ServiceResult.Success(cleaned)
            }
        }

    override suspend fun requestPanicWipe(): ServiceResult<Unit> =
        mutex.withLock {
            _wipeState.value = WipeState.Wiping
            started = false
            simulatedBlePeers = 0
            contactMap.clear()
            unreadCounts.clear()
            messagesByContact.value = emptyMap()
            _localIdentity.value = null
            _internetConsent.value =
                InternetConsentState(
                    mode = InternetMode.OFF,
                    configuredRelays = MessagingServiceContractRules.DEFAULT_SEED_NOSTR_RELAYS,
                )
            _wipeState.value = WipeState.Completed
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    public suspend fun simulateBlePeerCount(peerCount: Int) {
        mutex.withLock {
            simulatedBlePeers = peerCount.coerceAtLeast(0)
            reconcilePendingMessageStatesLocked()
            rebuildSnapshots()
        }
    }

    public suspend fun simulateAdvanceDeliveryState(
        messageId: MessageId,
        newState: DeliveryState,
    ) {
        mutex.withLock {
            val owner = findMessageOwnerLocked(messageId) ?: return
            val updated =
                messagesByContact.value[owner].orEmpty().map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(
                            deliveryState = newState,
                            transportsUsed = msg.transportsUsed + extractTransport(newState),
                        )
                    } else {
                        msg
                    }
                }
            messagesByContact.value = messagesByContact.value + (owner to updated)
            rebuildSnapshots()
        }
    }

    public suspend fun simulateIncomingRequest(
        displayName: String,
        body: String,
        viaTransport: TransportKind = TransportKind.BLE,
    ): ContactRecord =
        mutex.withLock {
            val gen = keyGenerationCounter.getAndIncrement()
            val edHex = FakeIdentityCodec.deterministicHex(32, "req-ed-$gen")
            val xHex = FakeIdentityCodec.deterministicHex(32, "req-x-$gen")
            val id = ContactId(edHex)
            val record =
                ContactRecord(
                    id = id,
                    displayName = displayName,
                    ed25519PublicKeyHex = edHex,
                    x25519PublicKeyHex = xHex,
                    keyId = FakeIdentityCodec.deriveKeyIdHex(edHex, xHex),
                    fingerprint = FakeIdentityCodec.deriveFingerprint(edHex, xHex),
                    verificationStatus = VerificationStatus.UNVERIFIED,
                    relation = ContactRelation.MESSAGE_REQUEST,
                    addedAtEpochMillis = clockMs(),
                )
            contactMap[id] = record
            val now = clockMs()
            appendMessageLocked(
                id,
                ChatMessage(
                    id = nextMessageId(),
                    contactId = id,
                    direction = MessageDirection.INBOUND,
                    body = body,
                    createdAtEpochMillis = now,
                    expiresAtEpochMillis = now + DEFAULT_EXPIRY_MS,
                    deliveryState = DeliveryState.Delivered(viaTransport, now),
                    transportsUsed = setOf(viaTransport),
                ),
            )
            unreadCounts[id] = (unreadCounts[id] ?: 0) + 1
            rebuildSnapshots()
            record
        }

    public suspend fun simulateContactKeyChange(contactId: ContactId) {
        mutex.withLock {
            val existing = contactMap[contactId] ?: return
            val rotatedXHex = FakeIdentityCodec.deterministicHex(32, "rot-x-${keyGenerationCounter.getAndIncrement()}")
            contactMap[contactId] =
                existing.copy(
                    x25519PublicKeyHex = rotatedXHex,
                    previousKeyId = existing.keyId,
                    keyId = FakeIdentityCodec.deriveKeyIdHex(existing.ed25519PublicKeyHex, rotatedXHex),
                    fingerprint = FakeIdentityCodec.deriveFingerprint(existing.ed25519PublicKeyHex, rotatedXHex),
                    verificationStatus = VerificationStatus.KEY_CHANGED,
                    verifiedAtEpochMillis = null,
                )
            rebuildSnapshots()
        }
    }

    private fun extractTransport(state: DeliveryState): Set<TransportKind> =
        when (state) {
            is DeliveryState.Sent -> setOf(state.transport)
            is DeliveryState.SentUnconfirmed -> setOf(state.transport)
            is DeliveryState.Delivered -> setOf(state.transport)
            else -> emptySet()
        }

    private fun validateSendTarget(
        contactId: ContactId,
        body: String,
    ): ServiceResult.Failure? {
        val contact = contactMap[contactId]
        val byteLen = body.encodeToByteArray().size
        return when {
            _localIdentity.value == null -> ServiceResult.Failure(ServiceError.ServiceWiped)
            contact == null -> ServiceResult.Failure(ServiceError.ContactNotFound(contactId))
            contact.relation == ContactRelation.BLOCKED -> ServiceResult.Failure(ServiceError.ContactBlocked(contactId))
            body.isBlank() -> ServiceResult.Failure(ServiceError.InvalidInput("Message must not be blank"))
            byteLen > MessagingServiceContractRules.MAX_CHAT_TEXT_BYTES ->
                ServiceResult.Failure(
                    ServiceError.MessageTooLarge(byteLen, MessagingServiceContractRules.MAX_CHAT_TEXT_BYTES),
                )
            else -> null
        }
    }

    private fun upsertContactLocked(
        displayName: String,
        edHex: String,
        xHex: String,
    ): ContactRecord {
        val id = ContactId(edHex)
        val existing = contactMap[id]
        val newKeyId = FakeIdentityCodec.deriveKeyIdHex(edHex, xHex)
        val fingerprint = FakeIdentityCodec.deriveFingerprint(edHex, xHex)
        val record =
            when {
                existing != null && existing.x25519PublicKeyHex != xHex ->
                    existing.copy(
                        displayName = displayName,
                        x25519PublicKeyHex = xHex,
                        previousKeyId = existing.keyId,
                        keyId = newKeyId,
                        fingerprint = fingerprint,
                        verificationStatus = VerificationStatus.KEY_CHANGED,
                        verifiedAtEpochMillis = null,
                    )
                existing != null -> existing.copy(displayName = displayName, relation = ContactRelation.CONTACT)
                else ->
                    ContactRecord(
                        id = id,
                        displayName = displayName,
                        ed25519PublicKeyHex = edHex,
                        x25519PublicKeyHex = xHex,
                        keyId = newKeyId,
                        fingerprint = fingerprint,
                        verificationStatus = VerificationStatus.UNVERIFIED,
                        relation = ContactRelation.CONTACT,
                        addedAtEpochMillis = clockMs(),
                    )
            }
        contactMap[id] = record
        return record
    }

    private fun computePendingStateForCurrentRoutes(): DeliveryState =
        if (simulatedBlePeers == 0 && !_internetConsent.value.isInternetActive) {
            DeliveryState.WaitingInternetOff
        } else {
            DeliveryState.Queued
        }

    private fun reconcilePendingMessageStatesLocked() {
        val targetPending = computePendingStateForCurrentRoutes()
        messagesByContact.value =
            messagesByContact.value.mapValues { (_, list) ->
                list.map { msg ->
                    if (isPendingState(msg.deliveryState)) msg.copy(deliveryState = targetPending) else msg
                }
            }
    }

    private fun isPendingState(state: DeliveryState): Boolean =
        state == DeliveryState.Queued || state == DeliveryState.WaitingInternetOff

    private fun appendMessageLocked(
        contactId: ContactId,
        message: ChatMessage,
    ) {
        messagesByContact.value =
            messagesByContact.value + (contactId to (messagesByContact.value[contactId].orEmpty() + message))
    }

    private fun findMessageOwnerLocked(messageId: MessageId): ContactId? =
        messagesByContact.value.entries
            .firstOrNull { (_, msgs) -> msgs.any { it.id == messageId } }
            ?.key

    private fun rebuildSnapshots() {
        val allContacts = contactMap.values.toList()
        _contacts.value = allContacts.filter { it.relation != ContactRelation.MESSAGE_REQUEST }
        _messageRequests.value = allContacts.filter { it.relation == ContactRelation.MESSAGE_REQUEST }
        _conversations.value = buildConversationSummaries(allContacts)
        _meshStatus.value = buildMeshStatus()
    }

    private fun buildConversationSummaries(allContacts: List<ContactRecord>): List<ConversationSummary> {
        val allMsgs = messagesByContact.value
        return allContacts
            .filter { it.relation == ContactRelation.CONTACT }
            .map { contact ->
                val thread = allMsgs[contact.id].orEmpty()
                val last = thread.lastOrNull()
                val pending =
                    thread.count {
                        it.direction == MessageDirection.OUTBOUND &&
                            isPendingState(it.deliveryState)
                    }
                ConversationSummary(
                    contact = contact,
                    lastMessagePreview = last?.body,
                    lastActivityEpochMillis = last?.createdAtEpochMillis,
                    unreadCount = unreadCounts[contact.id] ?: 0,
                    pendingOutboundCount = pending,
                )
            }.sortedByDescending { it.lastActivityEpochMillis ?: it.contact.addedAtEpochMillis }
    }

    private fun buildMeshStatus(): MeshStatus {
        val consent = _internetConsent.value
        val activeRelays = if (consent.isInternetActive) consent.configuredRelays.size else 0
        val totalQueued =
            messagesByContact.value.values.flatten().count {
                it.direction == MessageDirection.OUTBOUND && isPendingState(it.deliveryState)
            }
        val bleAvailability =
            when {
                !started && _wipeState.value == WipeState.Completed -> TransportAvailability.DISABLED
                simulatedBlePeers > 0 -> TransportAvailability.ACTIVE
                else -> TransportAvailability.UNAVAILABLE
            }
        val nostrAvailability =
            if (consent.isInternetActive &&
                activeRelays > 0
            ) {
                TransportAvailability.ACTIVE
            } else {
                TransportAvailability.DISABLED
            }
        return MeshStatus(
            transports =
                listOf(
                    TransportStatus(TransportKind.BLE, bleAvailability, simulatedBlePeers),
                    TransportStatus(TransportKind.INTERNET_NOSTR, nostrAvailability, activeRelays),
                ),
            blePeerCount = simulatedBlePeers,
            connectedRelayCount = activeRelays,
            queuedOutboundCount = totalQueued,
            isForegroundServiceRequired = started,
        )
    }

    private fun seedInitialDemoState() {
        val seeded = FakeDemoSeed.create(now = clockMs(), nextMessageId = ::nextMessageId)
        seeded.contacts.forEach { contact -> contactMap[contact.id] = contact }
        messagesByContact.value = seeded.messagesByContact
    }

    override suspend fun clearConversation(contactId: ContactId): ServiceResult<Unit> =
        mutex.withLock {
            messagesByContact.value = messagesByContact.value - contactId
            unreadCounts.remove(contactId)
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    override suspend fun clearAllChatHistory(): ServiceResult<Unit> =
        mutex.withLock {
            messagesByContact.value = emptyMap()
            unreadCounts.clear()
            rebuildSnapshots()
            ServiceResult.Success(Unit)
        }

    private fun nextMessageId(): MessageId =
        MessageId(FakeIdentityCodec.deterministicHex(16, "msg-${messageCounter.getAndIncrement()}"))

    private companion object {
        private const val DEFAULT_EXPIRY_MS: Long = 86_400_000L
    }
}
