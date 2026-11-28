package com.omnimesh.core.routing

import com.omnimesh.core.bundle.OmbBundleCodec
import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.envelope.WireFrameCodec
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.QueueStore
import com.omnimesh.core.transport.InboundFrame
import com.omnimesh.core.transport.PeerId
import com.omnimesh.core.transport.TransportId

public data class OmbImportReport(
    val validatedFrames: Int,
    val newlyDeliveredMessages: Int,
    val newlyVerifiedReceipts: Int,
    val framesRelayed: Int,
    val duplicatesDropped: Int,
)

/**
 * Pure-Kotlin bridge connecting the persistent [QueueStore] and [MeshRouter] to out-of-band
 * Phase 2–6 transports: signed `.omb` Sneakernet bundles, Animated QR fountain streams,
 * Wi-Fi Direct transfers, Ultrasonic Audio, and LoRa bridges.
 */
public class OmbBundleBridge(
    private val crypto: CryptoBackend,
    private val clock: OmniClock,
    private val keyStore: KeyStore,
    private val queueStore: QueueStore,
    private val router: MeshRouter,
) {
    /**
     * Collects all currently queued non-expired encrypted wire frames (both own outbound messages
     * and third-party relay entries), deduplicated by mutable-field-independent content digest.
     */
    public suspend fun collectPendingEncryptedFrames(maxEntries: Int = OmbBundleCodec.MAX_ENTRIES): List<Bytes> {
        val nowWall = clock.nowWallMs()
        val entries = queueStore.listPendingEntries(nowWall, maxEntries)
        val seenDigests = LinkedHashSet<Bytes>()
        val result = mutableListOf<Bytes>()
        for (entry in entries) {
            if (entry.expiresAtMs <= nowWall || result.size >= maxEntries) continue
            for (frag in queueStore.getFragments(entry.msgId)) {
                if (result.size >= maxEntries) break
                val raw = frag.frameBytes.toByteArray()
                val digest = WireFrameCodec.computeDedupeContentDigest(crypto, raw)
                if (seenDigests.add(digest)) {
                    result.add(frag.frameBytes)
                }
            }
        }
        return result
    }

    /**
     * Exports all pending encrypted queued frames into a signed Phase 2 `.omb` Sneakernet bundle.
     */
    public suspend fun exportPendingOmbBundle(retentionMs: Long = OmbBundleCodec.MAX_RETENTION_MS): ByteArray {
        val frames = collectPendingEncryptedFrames()
        require(frames.isNotEmpty()) { "No queued encrypted messages available to export" }
        return OmbBundleCodec.exportSignedBundle(
            crypto = crypto,
            keyStore = keyStore,
            encryptedWireFrames = frames,
            createdAtMs = clock.nowWallMs(),
            retentionMs = retentionMs,
        )
    }

    /**
     * Validates a signed Phase 2 `.omb` bundle, deduplicates frames, and ingests every frame
     * into [MeshRouter.onInboundFrame] so recipient messages deliver to chat and third-party frames relay.
     */
    public suspend fun importOmbBundle(
        rawBundle: ByteArray,
        transportId: TransportId = TransportId.SNEAKERNET,
    ): OmbImportReport {
        val nowWall = clock.nowWallMs()
        val bundle = OmbBundleCodec.importAndValidateBundle(crypto, rawBundle, nowWall)
        val before = router.telemetry()
        val peer = PeerId("${transportId.wireName}:${bundle.exporterEd25519Pk.toHexLower().take(12)}")
        for (frame in bundle.frames) {
            router.onInboundFrame(
                InboundFrame(
                    transportId = transportId,
                    bytes = frame.toByteArray(),
                    fromPeer = peer,
                    receivedAtMonotonicMs = clock.nowMonotonicMs(),
                    receivedAtWallMs = clock.nowWallMs(),
                ),
            )
        }
        val after = router.telemetry()
        return OmbImportReport(
            validatedFrames = bundle.frames.size,
            newlyDeliveredMessages = after.messagesDelivered - before.messagesDelivered,
            newlyVerifiedReceipts = after.receiptsVerified - before.receiptsVerified,
            framesRelayed = after.framesRelayed - before.framesRelayed,
            duplicatesDropped = after.duplicateFragmentsDropped - before.duplicateFragmentsDropped,
        )
    }

    /**
     * Ingests a single raw encrypted wire frame received from an out-of-band transport
     * (Animated QR, Wi-Fi Direct, Ultrasonic Audio, or LoRa bridge) into [MeshRouter].
     */
    public suspend fun ingestExternalWireFrame(
        transportId: TransportId,
        rawFrame: ByteArray,
        peerHint: String,
    ) {
        router.onInboundFrame(
            InboundFrame(
                transportId = transportId,
                bytes = rawFrame,
                fromPeer = PeerId(peerHint),
                receivedAtMonotonicMs = clock.nowMonotonicMs(),
                receivedAtWallMs = clock.nowWallMs(),
            ),
        )
    }
}
