package com.omnimesh.core.routing

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.envelope.EnvelopeProcessor
import com.omnimesh.core.envelope.OpenedEnvelope
import com.omnimesh.core.envelope.ParsedWireFrame
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.envelope.ProtocolError
import com.omnimesh.core.envelope.ProtocolException
import com.omnimesh.core.envelope.TextChatData
import com.omnimesh.core.envelope.WireFrameCodec
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactStore
import com.omnimesh.core.store.ContactTrustState
import com.omnimesh.core.store.MessageStore
import com.omnimesh.core.store.MessageTimestamps
import com.omnimesh.core.store.PartialAssemblyMeta
import com.omnimesh.core.store.PartialFrameHeader
import com.omnimesh.core.store.QueueEntry
import com.omnimesh.core.store.QueueRetryState
import com.omnimesh.core.store.QueueStore
import com.omnimesh.core.store.SeenCache
import com.omnimesh.core.store.SeenLookupResult
import com.omnimesh.core.store.SettingsStore
import com.omnimesh.core.store.StoredContact
import com.omnimesh.core.store.StoredDeliveryStatus
import com.omnimesh.core.store.StoredMessage
import com.omnimesh.core.store.StoredWireFragment
import com.omnimesh.core.transport.InboundFrame
import com.omnimesh.core.transport.SendResult
import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportCategory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

public data class RouterTelemetry(
    val conflictingFragmentsDetected: Int = 0,
    val duplicateFragmentsDropped: Int = 0,
    val framesRelayed: Int = 0,
    val messagesDelivered: Int = 0,
    val receiptsVerified: Int = 0,
)

public data class BatteryStatus(
    val percent: Int = 100,
    val isCharging: Boolean = true,
)

/**
 * Core DTN Router implementing Phase 1 controlled flooding, save-before-send dispatch,
 * dual-bound opaque relay retention, deduplication, signed delivery receipts, and hard
 * global Internet Mode policy enforcement (`A1.1`).
 */
public class MeshRouter(
    private val crypto: CryptoBackend,
    private val clock: OmniClock,
    private val keyStore: KeyStore,
    private val messageStore: MessageStore,
    private val queueStore: QueueStore,
    private val seenCache: SeenCache,
    private val contactStore: ContactStore,
    private val settingsStore: SettingsStore,
    private val transports: List<Transport>,
    private val envelopeProcessor: EnvelopeProcessor = EnvelopeProcessor(crypto, keyStore),
    private val abuseGuard: MeshAbuseGuard = MeshAbuseGuard(),
    private val batteryProvider: () -> BatteryStatus = { BatteryStatus() },
    private val random: Random = Random.Default,
) {
    private val dispatcher: OutboundTransportDispatcher =
        OutboundTransportDispatcher(
            crypto = crypto,
            clock = clock,
            keyStore = keyStore,
            queueStore = queueStore,
            settingsStore = settingsStore,
            transports = transports,
            envelopeProcessor = envelopeProcessor,
            abuseGuard = abuseGuard,
            batteryProvider = batteryProvider,
            random = random,
        )

    private val conflicts = AtomicInteger(0)
    private val duplicates = AtomicInteger(0)
    private val relayed = AtomicInteger(0)
    private val delivered = AtomicInteger(0)
    private val receipts = AtomicInteger(0)

    public fun telemetry(): RouterTelemetry =
        RouterTelemetry(
            conflictingFragmentsDetected = conflicts.get(),
            duplicateFragmentsDropped = duplicates.get(),
            framesRelayed = relayed.get(),
            messagesDelivered = delivered.get(),
            receiptsVerified = receipts.get(),
        )

    /**
     * Save-before-send outbound chat flow:
     * Seals, fragments, persists atomically in `QueueStore` + `MessageStore`, then attempts dispatch.
     */
    public suspend fun enqueueAndSendChat(
        recipient: StoredContact,
        text: String,
        replyToMsgIdHex: String = "",
    ): StoredMessage {
        val nowWall = clock.nowWallMs()
        val sealed =
            envelopeProcessor.sealDirectMessage(
                recipientEd25519Pk = recipient.ed25519Pk,
                recipientX25519Pk = recipient.x25519Pk,
                recipientKeyId = recipient.keyId,
                chat = TextChatData(text = text, replyToMsgIdHex = replyToMsgIdHex),
                createdAtMs = nowWall,
            )

        val storedMessage =
            StoredMessage(
                msgId = sealed.msgId,
                conversationPeerEd25519Pk = recipient.ed25519Pk,
                direction = MessageDirection.OUTBOUND,
                text = text,
                replyToMsgIdHex = replyToMsgIdHex.ifEmpty { null },
                timestamps =
                    MessageTimestamps(
                        createdAtMs = sealed.createdAtMs,
                        expiresAtMs = sealed.expiresAtMs,
                        savedAtMs = nowWall,
                    ),
                deliveryStatus = StoredDeliveryStatus.QUEUED,
                transportsUsed = emptySet(),
                isRequest = false,
            )

        val wireFrags =
            sealed.wireFrames.mapIndexed { idx, frame ->
                StoredWireFragment(
                    msgId = sealed.msgId,
                    fragIndex = idx,
                    fragTotal = sealed.wireFrames.size,
                    frameBytes = frame,
                )
            }
        val entry =
            QueueEntry(
                msgId = sealed.msgId,
                msgType = ProtocolConstants.MSG_TYPE_DIRECT_MESSAGE,
                recipientX25519Pk = recipient.x25519Pk,
                isRelayedThirdParty = false,
                sourcePeerHint = null,
                createdAtMs = sealed.createdAtMs,
                expiresAtMs = sealed.expiresAtMs,
                relayExpirySec = sealed.relayExpirySec,
                retryState =
                    QueueRetryState(
                        attemptCount = 0,
                        nextRetryAtMs = nowWall,
                        status = StoredDeliveryStatus.QUEUED,
                    ),
            )

        // INVARIANT: Persist durably BEFORE attempting any transport transmission!
        queueStore.enqueueOutboundAtomic(chatMessage = storedMessage, entry = entry, fragments = wireFrags)

        // Record our own fragments in SeenCache so mesh echoes are dropped as duplicates.
        val relayExpiryMs = sealed.relayExpirySec * 1000L + ProtocolConstants.CLOCK_SKEW_GRACE_MS
        for (frag in wireFrags) {
            val digest = WireFrameCodec.computeDedupeContentDigest(crypto, frag.frameBytes.toByteArray())
            seenCache.checkAndRecord(sealed.msgId, frag.fragIndex, digest, nowWall, relayExpiryMs)
        }

        processDueQueue()
        return messageStore.getMessage(sealed.msgId) ?: storedMessage
    }

    /**
     * Dispatches all due outbound & relayed entries over currently eligible available transports.
     * Strictly enforces global `InternetMode` (zero internet sends when `OFF`).
     */
    public suspend fun processDueQueue(): Int {
        val nowWall = clock.nowWallMs()
        val settings = settingsStore.getSettings()
        enforceAutoOffIfExpired(settings.internetMode, settings.autoOffAtEpochMillis, nowWall)
        val activeMode = settingsStore.getSettings().internetMode
        val due = queueStore.listDueEntries(nowWall)
        var dispatchedCount = 0

        for (entry in due) {
            if (entry.expiresAtMs < nowWall) {
                if (!entry.isRelayedThirdParty) {
                    messageStore.markExpired(entry.msgId)
                }
                queueStore.completeAndRemove(entry.msgId)
                continue
            }
            if (dispatchQueueEntry(entry, activeMode, nowWall)) {
                dispatchedCount++
            }
        }
        return dispatchedCount
    }

    private suspend fun dispatchQueueEntry(
        entry: QueueEntry,
        internetMode: InternetMode,
        nowWall: Long,
    ): Boolean {
        val fragments = queueStore.getFragments(entry.msgId)
        if (fragments.isEmpty()) {
            queueStore.completeAndRemove(entry.msgId)
            return false
        }

        val eligibleTransports = dispatcher.eligibleTransportsFor(entry, internetMode)
        var sentOnAny = false
        var sentOnOneWayOnly = true

        for (transport in eligibleTransports) {
            val allFragsSent =
                fragments.all { frag ->
                    val res = dispatcher.sendFragmentViaTransport(transport, entry, frag, internetMode, nowWall)
                    res is SendResult.Sent
                }
            if (allFragsSent) {
                sentOnAny = true
                if (!transport.estimatedCost().isOneWay) {
                    sentOnOneWayOnly = false
                }
                recordOwnChatSendIfNeeded(entry, transport)
            }
        }

        return finalizeDispatchedEntry(
            entry = entry,
            fragmentsCount = fragments.size,
            sentOnAny = sentOnAny,
            sentOnOneWayOnly = sentOnOneWayOnly,
            nowWall = nowWall,
        )
    }

    private suspend fun recordOwnChatSendIfNeeded(
        entry: QueueEntry,
        transport: Transport,
    ) {
        if (!entry.isRelayedThirdParty && entry.msgType == ProtocolConstants.MSG_TYPE_DIRECT_MESSAGE) {
            val nextStatus =
                if (transport.estimatedCost().isOneWay) {
                    StoredDeliveryStatus.SENT_UNCONFIRMED
                } else {
                    StoredDeliveryStatus.SENT
                }
            messageStore.recordOutboundTransportSend(entry.msgId, transport.id.kind, nextStatus)
        }
    }

    private suspend fun finalizeDispatchedEntry(
        entry: QueueEntry,
        fragmentsCount: Int,
        sentOnAny: Boolean,
        sentOnOneWayOnly: Boolean,
        nowWall: Long,
    ): Boolean {
        when {
            entry.isRelayedThirdParty && sentOnAny -> {
                relayed.addAndGet(fragmentsCount)
                queueStore.completeAndRemove(entry.msgId)
            }

            entry.isRelayedThirdParty ->
                dispatcher.scheduleNextBackoff(entry, sentOnAny = false, sentOnOneWayOnly = false, nowWall = nowWall)

            entry.msgType == ProtocolConstants.MSG_TYPE_DELIVERY_RECEIPT && sentOnAny ->
                queueStore.completeAndRemove(entry.msgId)

            else ->
                dispatcher.scheduleNextBackoff(
                    entry,
                    sentOnAny = sentOnAny,
                    sentOnOneWayOnly = sentOnOneWayOnly,
                    nowWall = nowWall,
                )
        }
        return sentOnAny
    }

    /**
     * Handles a single inbound raw wire frame from any transport adapter.
     */
    public suspend fun onInboundFrame(frame: InboundFrame): InboundOutcome {
        val nowWall = clock.nowWallMs()
        val neighborKey = "${frame.transportId.wireName}:${frame.fromPeer?.value ?: "broadcast"}"
        return if (!abuseGuard.allowNeighborFragment(neighborKey, nowWall)) {
            InboundOutcome.Dropped("RATE_LIMITED")
        } else {
            try {
                val parsed = WireFrameCodec.parseAndValidate(frame.bytes, nowWall / 1000L)
                processParsedInbound(parsed, frame, neighborKey, nowWall)
            } catch (e: ProtocolException) {
                InboundOutcome.Dropped(e.error.name)
            }
        }
    }

    private suspend fun processParsedInbound(
        parsed: ParsedWireFrame,
        frame: InboundFrame,
        neighborKey: String,
        nowWall: Long,
    ): InboundOutcome {
        if (!parsed.forwardCompatRelayOnly && messageStore.hasDeliveredMarker(parsed.header.msgId)) {
            duplicates.incrementAndGet()
            return InboundOutcome.Duplicate
        }

        val cappedExpiryWallMs = dispatcher.computeDualBoundExpiryWallMs(parsed.header.relayExpirySec, nowWall)
        val digest = WireFrameCodec.computeDedupeContentDigest(crypto, frame.bytes)
        val seen =
            seenCache.checkAndRecord(
                parsed.header.msgId,
                parsed.header.fragIndex,
                digest,
                nowWall,
                cappedExpiryWallMs,
            )

        return when (seen) {
            SeenLookupResult.Duplicate -> {
                duplicates.incrementAndGet()
                InboundOutcome.Duplicate
            }

            SeenLookupResult.Conflict -> {
                conflicts.incrementAndGet()
                abuseGuard.penalizeNeighborConflict(neighborKey, nowWall)
                InboundOutcome.ConflictFlagged
            }

            SeenLookupResult.New -> routeNewInboundFrame(parsed, frame, neighborKey, nowWall, cappedExpiryWallMs)
        }
    }

    private suspend fun routeNewInboundFrame(
        parsed: ParsedWireFrame,
        frame: InboundFrame,
        neighborKey: String,
        nowWall: Long,
        cappedExpiryWallMs: Long,
    ): InboundOutcome =
        if (parsed.forwardCompatRelayOnly) {
            maybeRelayFrame(parsed, frame, nowWall, cappedExpiryWallMs)
            InboundOutcome.RelayedForwardCompat
        } else {
            val localOutcome = handleLocalReassembly(parsed, frame, neighborKey, nowWall)
            if (localOutcome is InboundOutcome.PartialBuffered || localOutcome is InboundOutcome.NotForLocalNode) {
                maybeRelayFrame(parsed, frame, nowWall, cappedExpiryWallMs)
            }
            localOutcome
        }

    private suspend fun handleLocalReassembly(
        parsed: ParsedWireFrame,
        frame: InboundFrame,
        neighborKey: String,
        nowWall: Long,
    ): InboundOutcome {
        val msgId = parsed.header.msgId
        val quotaRejection = checkNeighborPartialQuota(msgId, neighborKey, nowWall)
        if (quotaRejection != null) return quotaRejection

        val partialMeta = buildPartialMeta(parsed, neighborKey, nowWall)
        val updated = messageStore.upsertPartialFragment(partialMeta, parsed.header.fragIndex, parsed.fragPayload)
        val expectedMask =
            if (updated?.header?.fragTotal == 32) {
                -1
            } else {
                (1 shl (updated?.header?.fragTotal ?: 0)) - 1
            }
        return when {
            updated == null -> {
                conflicts.incrementAndGet()
                abuseGuard.penalizeNeighborConflict(neighborKey, nowWall)
                InboundOutcome.ConflictFlagged
            }

            updated.receivedBitmap != expectedMask -> InboundOutcome.PartialBuffered
            else -> reassembleAndOpen(parsed, frame, nowWall)
        }
    }

    private suspend fun checkNeighborPartialQuota(
        msgId: Bytes,
        neighborKey: String,
        nowWall: Long,
    ): InboundOutcome? {
        val existingMeta = messageStore.getPartialMeta(msgId)
        return when {
            existingMeta != null -> null
            !abuseGuard.allowNeighborMessage(neighborKey, nowWall) ->
                InboundOutcome.Dropped("NEIGHBOR_MSG_RATE_LIMITED")

            messageStore.countActivePartialsForNeighbor(neighborKey) >=
                ProtocolConstants.MAX_INCOMPLETE_PER_NEIGHBOR ->
                InboundOutcome.Dropped("MAX_INCOMPLETE_PER_NEIGHBOR")

            else -> null
        }
    }

    private fun buildPartialMeta(
        parsed: ParsedWireFrame,
        neighborKey: String,
        nowWall: Long,
    ): PartialAssemblyMeta =
        PartialAssemblyMeta(
            msgId = parsed.header.msgId,
            header =
                PartialFrameHeader(
                    version = parsed.header.version,
                    msgType = parsed.header.msgType,
                    immutableFlags = parsed.header.immutableFlags,
                    fragTotal = parsed.header.fragTotal,
                    totalEncryptedLen = parsed.totalEncryptedLen,
                    relayExpirySec = parsed.header.relayExpirySec,
                ),
            sourceNeighborKey = neighborKey,
            firstSeenWallMs = nowWall,
            timeoutAtWallMs = nowWall + ProtocolConstants.REASSEMBLY_TIMEOUT_MS,
            receivedBitmap = 0,
        )

    private suspend fun reassembleAndOpen(
        parsed: ParsedWireFrame,
        frame: InboundFrame,
        nowWall: Long,
    ): InboundOutcome {
        val msgId = parsed.header.msgId
        val parts = messageStore.getAllPartialFragments(msgId)
        val totalSize = parts.sumOf { it.size }
        if (totalSize != parsed.totalEncryptedLen) {
            messageStore.deletePartial(msgId)
            return InboundOutcome.Dropped(ProtocolError.REASSEMBLY_LEN_MISMATCH.name)
        }

        val blob = ByteArray(totalSize)
        var offset = 0
        for (part in parts) {
            val bytes = part.toByteArray()
            System.arraycopy(bytes, 0, blob, offset, bytes.size)
            offset += bytes.size
        }

        return try {
            val opened = envelopeProcessor.openReassembled(parsed.header, parsed.totalEncryptedLen, blob, nowWall)
            processVerifiedEnvelope(opened, frame, nowWall)
        } catch (e: ProtocolException) {
            messageStore.deletePartial(msgId)
            if (e.error == ProtocolError.NOT_FOR_RECIPIENT) {
                InboundOutcome.NotForLocalNode
            } else {
                InboundOutcome.Dropped(e.error.name)
            }
        }
    }

    private suspend fun processVerifiedEnvelope(
        opened: OpenedEnvelope,
        frame: InboundFrame,
        nowWall: Long,
    ): InboundOutcome {
        val inner = opened.inner
        val contact = contactStore.getByEd25519Pk(inner.senderEd25519Pk)

        if (contact?.trustState == ContactTrustState.BLOCKED) {
            messageStore.deletePartial(inner.msgId)
            return InboundOutcome.Dropped("BLOCKED_SENDER")
        }

        if (contact != null && (contact.keyId != inner.senderKeyId || contact.x25519Pk != inner.senderX25519Pk)) {
            contactStore.markKeyChanged(inner.senderEd25519Pk, inner.senderX25519Pk, inner.senderKeyId)
        }

        return if (opened.msgType == ProtocolConstants.MSG_TYPE_DELIVERY_RECEIPT) {
            processVerifiedReceipt(opened, frame, nowWall)
        } else {
            processVerifiedChat(opened, contact, frame, nowWall)
        }
    }

    private suspend fun processVerifiedReceipt(
        opened: OpenedEnvelope,
        frame: InboundFrame,
        nowWall: Long,
    ): InboundOutcome {
        val inner = opened.inner
        val receiptBody = inner.receipt ?: return InboundOutcome.Dropped("MISSING_RECEIPT")
        val confirmed =
            messageStore.commitVerifiedReceipt(
                receiptMsgId = inner.msgId,
                receiptExpiresAtMs = inner.expiresAtMs,
                ackedMsgId = receiptBody.ackedMsgId,
                receiptSenderEd25519Pk = inner.senderEd25519Pk,
                deliveredAtMs = nowWall,
                viaTransport = frame.transportId.kind,
            )
        if (confirmed) {
            queueStore.completeAndRemove(receiptBody.ackedMsgId)
            receipts.incrementAndGet()
        }
        return InboundOutcome.ReceiptConfirmed
    }

    private suspend fun processVerifiedChat(
        opened: OpenedEnvelope,
        contact: StoredContact?,
        frame: InboundFrame,
        nowWall: Long,
    ): InboundOutcome {
        val inner = opened.inner
        val chatBody = inner.chat ?: return InboundOutcome.Dropped("MISSING_CHAT")
        val isUnknownSender = contact == null || contact.trustState == ContactTrustState.UNKNOWN_REQUEST
        if (contact == null) {
            val fp =
                ProtocolCrypto.deriveFingerprint(
                    crypto,
                    inner.senderEd25519Pk.toByteArray(),
                    inner.senderX25519Pk.toByteArray(),
                )
            contactStore.upsertContact(
                StoredContact(
                    ed25519Pk = inner.senderEd25519Pk,
                    x25519Pk = inner.senderX25519Pk,
                    keyId = inner.senderKeyId,
                    displayName = "Unknown ${inner.senderKeyId.toHexLower().take(8)}",
                    trustState = ContactTrustState.UNKNOWN_REQUEST,
                    fingerprint = fp,
                    addedAtMs = nowWall,
                ),
            )
        }

        val stored =
            StoredMessage(
                msgId = inner.msgId,
                conversationPeerEd25519Pk = inner.senderEd25519Pk,
                direction = MessageDirection.INBOUND,
                text = chatBody.text,
                replyToMsgIdHex = chatBody.replyToMsgIdHex.ifEmpty { null },
                timestamps =
                    MessageTimestamps(
                        createdAtMs = inner.createdAtMs,
                        expiresAtMs = inner.expiresAtMs,
                        savedAtMs = nowWall,
                    ),
                deliveryStatus = StoredDeliveryStatus.DELIVERED_CONFIRMED,
                transportsUsed = setOf(frame.transportId.kind),
                isRequest = isUnknownSender,
                isRead = false,
            )

        val newlyDelivered = messageStore.commitVerifiedInboundMessage(stored)
        if (newlyDelivered) {
            delivered.incrementAndGet()
            // ANTI-ORACLE RULE: NEVER auto-send receipts to unknown or blocked senders!
            if (!isUnknownSender) {
                dispatcher.enqueueDeliveryReceipt(
                    inner.msgId,
                    inner.senderEd25519Pk,
                    inner.senderX25519Pk,
                    inner.senderKeyId,
                    inner.expiresAtMs,
                    nowWall,
                )
                processDueQueue()
            }
        }
        return InboundOutcome.DeliveredLocally
    }

    private suspend fun maybeRelayFrame(
        parsed: ParsedWireFrame,
        frame: InboundFrame,
        nowWall: Long,
        cappedExpiryWallMs: Long,
    ) {
        if (dispatcher.enqueueRelayFrameIfAllowed(parsed, frame, nowWall, cappedExpiryWallMs)) {
            processDueQueue()
        }
    }

    public suspend fun syncNostrConfiguration() {
        dispatcher.syncNostrConfiguration()
    }

    public suspend fun enforceAutoOffIfExpired(
        mode: InternetMode,
        autoOffAtEpochMillis: Long?,
        nowWall: Long = clock.nowWallMs(),
    ): Boolean {
        if (mode != InternetMode.OFF && autoOffAtEpochMillis != null && nowWall >= autoOffAtEpochMillis) {
            settingsStore.updateInternetMode(InternetMode.OFF, autoOffAtEpochMillis = null)
            syncNostrConfiguration()
            transports.filter { it.category == TransportCategory.INTERNET }.forEach { it.stop() }
            return true
        }
        return false
    }

    public suspend fun runRestartRecovery() {
        val nowWall = clock.nowWallMs()
        seenCache.pruneExpired(nowWall)
        messageStore.pruneExpiredPartials(nowWall)
        messageStore.pruneExpiredDeliveredMarkers(nowWall)
        val expiredIds = queueStore.recoverAfterRestart(nowWall)
        for (id in expiredIds) {
            messageStore.markExpired(id)
        }
        val settings = settingsStore.getSettings()
        enforceAutoOffIfExpired(settings.internetMode, settings.autoOffAtEpochMillis, nowWall)
    }
}

public sealed interface InboundOutcome {
    public data object DeliveredLocally : InboundOutcome

    public data object ReceiptConfirmed : InboundOutcome

    public data object PartialBuffered : InboundOutcome

    public data object NotForLocalNode : InboundOutcome

    public data object RelayedForwardCompat : InboundOutcome

    public data object Duplicate : InboundOutcome

    public data object ConflictFlagged : InboundOutcome

    public data class Dropped(
        val reason: String,
    ) : InboundOutcome
}
