package com.omnimesh.transport.ble

import java.security.SecureRandom

/**
 * Manages rotating 8-byte BLE ephemeral advertising IDs (`T-17`), active peer session tokens,
 * connection slot bounds, and per-peer ingress rate limits (`T-19`: 5 frames/sec/peer).
 *
 * Ephemeral peer tokens are strictly in-memory and never persisted across restarts.
 */
public class BleEphemeralPeerRegistry(
    private val rotationIntervalMs: Long = DEFAULT_ROTATION_INTERVAL_MS,
    private val maxConnectedPeers: Int = DEFAULT_MAX_CONNECTED_PEERS,
    private val maxFramesPerSecondPerPeer: Int = DEFAULT_MAX_FRAMES_PER_SECOND,
    private val randomBytesProvider: (Int) -> ByteArray = defaultSecureRandomBytes,
) {
    private data class PeerRateBucket(
        var windowStartMs: Long,
        var countInWindow: Int,
    )

    private var currentEphemeralId: ByteArray? = null
    private var currentEphemeralCreatedAtMs: Long = Long.MIN_VALUE
    private val connectedPeerMtu = LinkedHashMap<String, Int>()
    private val ingressBuckets = HashMap<String, PeerRateBucket>()

    @Synchronized
    public fun currentAdvertisingId(nowMonotonicMs: Long): ByteArray {
        val existing = currentEphemeralId
        val expired = existing == null || (nowMonotonicMs - currentEphemeralCreatedAtMs) >= rotationIntervalMs
        val active =
            if (expired) {
                val fresh = randomBytesProvider(EPHEMERAL_ID_BYTES)
                require(fresh.size == EPHEMERAL_ID_BYTES) { "Ephemeral ID must be $EPHEMERAL_ID_BYTES bytes" }
                currentEphemeralId = fresh
                currentEphemeralCreatedAtMs = nowMonotonicMs
                fresh
            } else {
                existing
            }
        return active.copyOf()
    }

    @Synchronized
    public fun registerPeer(
        peerToken: String,
        negotiatedMtu: Int = BleLinkFrameCodec.MIN_ATT_MTU,
    ): Boolean {
        val canAccept =
            peerToken.isNotBlank() &&
                (connectedPeerMtu.containsKey(peerToken) || connectedPeerMtu.size < maxConnectedPeers)
        if (canAccept) {
            connectedPeerMtu[peerToken] = negotiatedMtu.coerceAtLeast(BleLinkFrameCodec.MIN_ATT_MTU)
        }
        return canAccept
    }

    @Synchronized
    public fun updatePeerMtu(
        peerToken: String,
        negotiatedMtu: Int,
    ) {
        if (connectedPeerMtu.containsKey(peerToken)) {
            connectedPeerMtu[peerToken] = negotiatedMtu.coerceAtLeast(BleLinkFrameCodec.MIN_ATT_MTU)
        }
    }

    @Synchronized
    public fun removePeer(peerToken: String) {
        connectedPeerMtu.remove(peerToken)
        ingressBuckets.remove(peerToken)
    }

    @Synchronized
    public fun connectedPeers(): Set<String> = connectedPeerMtu.keys.toSet()

    @Synchronized
    public fun negotiatedMtuFor(peerToken: String): Int = connectedPeerMtu[peerToken] ?: BleLinkFrameCodec.MIN_ATT_MTU

    /**
     * Enforces bounded per-peer ingress rate (`T-19`) using a 1-second sliding window.
     */
    @Synchronized
    public fun allowInboundFrame(
        peerToken: String,
        nowMonotonicMs: Long,
    ): Boolean {
        val bucket = ingressBuckets[peerToken]
        return if (bucket == null || nowMonotonicMs - bucket.windowStartMs >= RATE_WINDOW_MS) {
            ingressBuckets[peerToken] = PeerRateBucket(windowStartMs = nowMonotonicMs, countInWindow = 1)
            true
        } else if (bucket.countInWindow < maxFramesPerSecondPerPeer) {
            bucket.countInWindow += 1
            true
        } else {
            false
        }
    }

    @Synchronized
    public fun clear() {
        connectedPeerMtu.clear()
        ingressBuckets.clear()
        currentEphemeralId = null
        currentEphemeralCreatedAtMs = Long.MIN_VALUE
    }

    public companion object {
        public const val EPHEMERAL_ID_BYTES: Int = 8
        public const val DEFAULT_ROTATION_INTERVAL_MS: Long = 240_000L // 4 minutes
        public const val DEFAULT_MAX_CONNECTED_PEERS: Int = 6
        public const val DEFAULT_MAX_FRAMES_PER_SECOND: Int = 20
        private const val RATE_WINDOW_MS: Long = 1_000L

        private val secureRandom = SecureRandom()
        private val defaultSecureRandomBytes: (Int) -> ByteArray = { length ->
            ByteArray(length).also(secureRandom::nextBytes)
        }
    }
}
