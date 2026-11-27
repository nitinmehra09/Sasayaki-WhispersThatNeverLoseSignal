package com.omnimesh.core.routing

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.envelope.DeliveryReceiptData
import com.omnimesh.core.envelope.EnvelopeProcessor
import com.omnimesh.core.envelope.ParsedWireFrame
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.envelope.WireFrameCodec
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.QueueEntry
import com.omnimesh.core.store.QueueRetryState
import com.omnimesh.core.store.QueueStore
import com.omnimesh.core.store.SettingsStore
import com.omnimesh.core.store.StoredDeliveryStatus
import com.omnimesh.core.store.StoredWireFragment
import com.omnimesh.core.transport.InboundFrame
import com.omnimesh.core.transport.NostrSubscriptionConfig
import com.omnimesh.core.transport.NostrTransportControl
import com.omnimesh.core.transport.SendResult
import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportCategory
import kotlin.math.min
import kotlin.random.Random

/**
 * Internal outbound transport selection, Nostr/local frame transmission, relay/receipt queueing,
 * and retry-backoff helper extracted from [MeshRouter] to keep routing orchestration concise.
 */
@Suppress("LongParameterList")
internal class OutboundTransportDispatcher(
    private val crypto: CryptoBackend,
    private val clock: OmniClock,
    private val keyStore: KeyStore,
    private val queueStore: QueueStore,
    private val settingsStore: SettingsStore,
    private val transports: List<Transport>,
    private val envelopeProcessor: EnvelopeProcessor,
    private val abuseGuard: MeshAbuseGuard,
    private val batteryProvider: () -> BatteryStatus,
    private val random: Random,
) {
    fun eligibleTransportsFor(
        entry: QueueEntry,
        internetMode: InternetMode,
    ): List<Transport> =
        transports.filter { transport ->
            if (!transport.isAvailable.value) return@filter false
            when (transport.category) {
                TransportCategory.INTERNET -> {
                    when (internetMode) {
                        InternetMode.OFF -> false
                        InternetMode.OWN_MESSAGES -> !entry.isRelayedThirdParty
                        InternetMode.BRIDGE -> true
                    }
                }

                TransportCategory.LOCAL_RADIO, TransportCategory.VIRTUAL, TransportCategory.ZERO_RADIO -> true
            }
        }

    suspend fun sendFragmentViaTransport(
        transport: Transport,
        entry: QueueEntry,
        frag: StoredWireFragment,
        internetMode: InternetMode,
        nowWall: Long,
    ): SendResult {
        val raw = frag.frameBytes.toByteArray()
        return if (transport is NostrTransportControl) {
            sendViaNostr(transport, entry, raw, internetMode, nowWall)
        } else {
            sendViaLocalTransport(transport, entry, raw)
        }
    }

    suspend fun scheduleNextBackoff(
        entry: QueueEntry,
        sentOnAny: Boolean,
        sentOnOneWayOnly: Boolean,
        nowWall: Long,
    ) {
        val nextAttempts = entry.retryState.attemptCount + 1
        val baseDelayMs = 5_000L
        val shift = min(nextAttempts - 1, 8)
        val rawDelay = min(baseDelayMs shl shift, 900_000L) // capped at 15 min
        val jitterFactor = 0.75 + random.nextDouble() * 0.50 // ±25%
        val nextRetryAt = nowWall + (rawDelay * jitterFactor).toLong()

        val nextStatus =
            when {
                entry.retryState.status == StoredDeliveryStatus.DELIVERED_CONFIRMED ->
                    StoredDeliveryStatus.DELIVERED_CONFIRMED

                sentOnAny && sentOnOneWayOnly -> StoredDeliveryStatus.SENT_UNCONFIRMED
                sentOnAny -> StoredDeliveryStatus.SENT
                entry.retryState.status == StoredDeliveryStatus.SENT &&
                    nowWall - entry.createdAtMs >= ProtocolConstants.RECEIPT_WAIT_UNCONFIRMED_MS ->
                    StoredDeliveryStatus.SENT_UNCONFIRMED

                else -> entry.retryState.status
            }

        queueStore.recordRetryScheduled(
            msgId = entry.msgId,
            retryState =
                QueueRetryState(
                    attemptCount = nextAttempts,
                    nextRetryAtMs = nextRetryAt,
                    status = nextStatus,
                ),
        )
    }

    fun computeDualBoundExpiryWallMs(
        relayExpirySec: Long,
        nowWallMs: Long,
    ): Long {
        val nowWallSec = nowWallMs / 1000L
        val remainingHintSec =
            (relayExpirySec - nowWallSec).coerceIn(0L, ProtocolConstants.PHASE1_MAX_RELAY_RETENTION_SEC)
        return nowWallMs + (remainingHintSec + ProtocolConstants.CLOCK_SKEW_GRACE_SEC) * 1000L
    }

    suspend fun enqueueDeliveryReceipt(
        ackedMsgId: Bytes,
        senderEd25519Pk: Bytes,
        senderX25519Pk: Bytes,
        senderKeyId: Bytes,
        originalExpiresAtMs: Long,
        nowWall: Long,
    ) {
        val receiptExpiry =
            maxOf(
                nowWall + 21_600_000L,
                min(
                    nowWall + ProtocolConstants.DEFAULT_EXPIRY_MS,
                    originalExpiresAtMs + 21_600_000L,
                ),
            )
        val sealed =
            envelopeProcessor.sealDeliveryReceipt(
                recipientEd25519Pk = senderEd25519Pk,
                recipientX25519Pk = senderX25519Pk,
                recipientKeyId = senderKeyId,
                receipt = DeliveryReceiptData(ackedMsgId = ackedMsgId, receivedAtMs = nowWall),
                createdAtMs = nowWall,
                expiresAtMs = receiptExpiry,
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
                msgType = ProtocolConstants.MSG_TYPE_DELIVERY_RECEIPT,
                recipientX25519Pk = senderX25519Pk,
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
        queueStore.enqueueOutboundAtomic(chatMessage = null, entry = entry, fragments = wireFrags)
    }

    suspend fun enqueueRelayFrameIfAllowed(
        parsed: ParsedWireFrame,
        frame: InboundFrame,
        nowWall: Long,
        cappedExpiryWallMs: Long,
    ): Boolean {
        val nextFrameBytes =
            if (abuseGuard.allowGlobalRelayFragment(nowWall)) {
                WireFrameCodec.decrementTtlForRelay(frame.bytes)
            } else {
                null
            }
        return if (nextFrameBytes == null) {
            false
        } else {
            val relayEntry =
                QueueEntry(
                    msgId = parsed.header.msgId,
                    msgType = parsed.header.msgType,
                    recipientX25519Pk = null,
                    isRelayedThirdParty = true,
                    sourcePeerHint = frame.fromPeer?.value,
                    createdAtMs = nowWall,
                    expiresAtMs = cappedExpiryWallMs,
                    relayExpirySec = parsed.header.relayExpirySec,
                    retryState =
                        QueueRetryState(
                            attemptCount = 0,
                            nextRetryAtMs = nowWall,
                            status = StoredDeliveryStatus.QUEUED,
                        ),
                )
            val frag =
                StoredWireFragment(
                    msgId = parsed.header.msgId,
                    fragIndex = parsed.header.fragIndex,
                    fragTotal = parsed.header.fragTotal,
                    frameBytes = Bytes.copyOf(nextFrameBytes),
                )
            queueStore.enqueueRelayFrame(relayEntry, frag)
            true
        }
    }

    suspend fun syncNostrConfiguration() {
        val settings = settingsStore.getSettings()
        val nowWall = clock.nowWallMs()
        val dayBucket = nowWall / ProtocolConstants.DEFAULT_EXPIRY_MS
        val mailboxTags =
            if (settings.internetMode == InternetMode.OFF || !keyStore.hasIdentity()) {
                emptySet()
            } else {
                val myXPk = keyStore.getOrCreateIdentity().x25519PublicKey.toByteArray()
                setOf(
                    ProtocolCrypto.deriveNostrMailboxTag(crypto, myXPk, dayBucket - 1),
                    ProtocolCrypto.deriveNostrMailboxTag(crypto, myXPk, dayBucket),
                    ProtocolCrypto.deriveNostrMailboxTag(crypto, myXPk, dayBucket + 1),
                )
            }
        val config =
            NostrSubscriptionConfig(
                mode = settings.internetMode,
                relayUrls = settings.nostrRelayUrls,
                ownMailboxTags = mailboxTags,
            )
        for (transport in transports) {
            if (transport is NostrTransportControl) {
                transport.configure(config)
            }
        }
    }

    private suspend fun sendViaNostr(
        transport: NostrTransportControl,
        entry: QueueEntry,
        raw: ByteArray,
        internetMode: InternetMode,
        nowWall: Long,
    ): SendResult =
        when {
            internetMode == InternetMode.OFF -> SendResult.Unavailable
            entry.isRelayedThirdParty -> sendBridgedViaNostr(transport, entry, raw, internetMode, nowWall)
            else -> {
                val rcptXPk = entry.recipientX25519Pk
                if (rcptXPk == null) {
                    SendResult.PermanentFailure("Missing recipient key")
                } else {
                    val dayBucket = nowWall / ProtocolConstants.DEFAULT_EXPIRY_MS
                    val mailboxTag = ProtocolCrypto.deriveNostrMailboxTag(crypto, rcptXPk.toByteArray(), dayBucket)
                    transport.sendAddressed(raw, mailboxTag, entry.relayExpirySec)
                }
            }
        }

    private suspend fun sendBridgedViaNostr(
        transport: NostrTransportControl,
        entry: QueueEntry,
        raw: ByteArray,
        internetMode: InternetMode,
        nowWall: Long,
    ): SendResult {
        val battery = batteryProvider()
        return when {
            internetMode != InternetMode.BRIDGE -> SendResult.Unavailable
            !abuseGuard.allowBridgeForward(raw.size, nowWall, battery.percent, battery.isCharging) ->
                SendResult.TransientFailure("Bridge budget exceeded")

            else -> transport.sendBridged(raw, entry.relayExpirySec)
        }
    }

    private suspend fun sendViaLocalTransport(
        transport: Transport,
        entry: QueueEntry,
        raw: ByteArray,
    ): SendResult {
        val peers = transport.connectedPeers.value
        val sourcePeer = entry.sourcePeerHint
        val shouldExcludeSource = entry.isRelayedThirdParty && sourcePeer != null && peers.isNotEmpty()
        return if (shouldExcludeSource) {
            val targets = peers.filter { it.value != sourcePeer }
            val sentCount = targets.count { target -> transport.send(raw, target) is SendResult.Sent }
            when {
                targets.isEmpty() -> SendResult.TransientFailure("No non-origin peers")
                sentCount > 0 -> SendResult.Sent
                else -> SendResult.TransientFailure("Peer send failed")
            }
        } else {
            transport.send(raw, peer = null)
        }
    }
}
