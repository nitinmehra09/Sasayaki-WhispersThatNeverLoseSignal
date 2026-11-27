package com.omnimesh.core.routing

/**
 * Deterministic token-bucket rate limiter enforcing Phase 0 abuse bounds (`docs/protocol-spec.md` §9).
 */
public class TokenBucket(
    private val capacity: Double,
    private val refillPerSecond: Double,
    initialNowMs: Long,
) {
    private var tokens: Double = capacity
    private var lastRefillMs: Long = initialNowMs

    public fun tryConsume(
        nowMs: Long,
        cost: Double = 1.0,
    ): Boolean {
        refill(nowMs)
        return if (tokens >= cost) {
            tokens -= cost
            true
        } else {
            false
        }
    }

    public fun penalize(
        nowMs: Long,
        penalty: Double,
    ) {
        refill(nowMs)
        tokens = maxOf(0.0, tokens - penalty)
    }

    private fun refill(nowMs: Long) {
        val elapsedMs = maxOf(0L, nowMs - lastRefillMs)
        if (elapsedMs > 0L) {
            tokens = minOf(capacity, tokens + (elapsedMs / 1000.0) * refillPerSecond)
            lastRefillMs = nowMs
        }
    }
}

public data class BridgePolicyLimits(
    val minBatteryPercentWhenUnplugged: Int = 20,
    val maxBridgedFramesPerMinute: Int = 10,
    val maxBridgedBurst: Int = 20,
    val maxBridgedFrameBytes: Int = 480,
    val maxBridgedBytesPerHour: Long = 512L * 1024L,
)

/**
 * Enforces per-neighbor message/fragment limits, global relay rate caps, and bridge mode budgets.
 */
public class MeshAbuseGuard(
    private val bridgeLimits: BridgePolicyLimits = BridgePolicyLimits(),
) {
    private val peerMessageBuckets = LinkedHashMap<String, TokenBucket>()
    private val peerFragBuckets = LinkedHashMap<String, TokenBucket>()
    private var globalRelayFragBucket: TokenBucket? = null
    private var bridgeFrameBucket: TokenBucket? = null
    private var bridgeHourWindowStartMs: Long = 0L
    private var bridgeBytesInHour: Long = 0L

    public fun allowNeighborMessage(
        neighborKey: String,
        nowMs: Long,
    ): Boolean {
        val bucket =
            peerMessageBuckets.getOrPut(neighborKey) {
                TokenBucket(capacity = 20.0, refillPerSecond = 10.0 / 60.0, initialNowMs = nowMs)
            }
        return bucket.tryConsume(nowMs)
    }

    public fun allowNeighborFragment(
        neighborKey: String,
        nowMs: Long,
    ): Boolean {
        val bucket =
            peerFragBuckets.getOrPut(neighborKey) {
                TokenBucket(capacity = 10.0, refillPerSecond = 5.0, initialNowMs = nowMs)
            }
        return bucket.tryConsume(nowMs)
    }

    public fun allowGlobalRelayFragment(nowMs: Long): Boolean {
        val bucket =
            globalRelayFragBucket
                ?: TokenBucket(capacity = 40.0, refillPerSecond = 20.0, initialNowMs = nowMs).also {
                    globalRelayFragBucket = it
                }
        return bucket.tryConsume(nowMs)
    }

    public fun penalizeNeighborConflict(
        neighborKey: String,
        nowMs: Long,
    ) {
        peerFragBuckets[neighborKey]?.penalize(nowMs, penalty = 5.0)
        peerMessageBuckets[neighborKey]?.penalize(nowMs, penalty = 4.0)
    }

    public fun allowBridgeForward(
        frameBytes: Int,
        nowMs: Long,
        batteryPercent: Int,
        isCharging: Boolean,
    ): Boolean {
        if (nowMs - bridgeHourWindowStartMs >= ONE_HOUR_MS) {
            bridgeHourWindowStartMs = nowMs
            bridgeBytesInHour = 0L
        }
        val batteryOk = isCharging || batteryPercent >= bridgeLimits.minBatteryPercentWhenUnplugged
        val sizeAndBudgetOk =
            frameBytes <= bridgeLimits.maxBridgedFrameBytes &&
                bridgeBytesInHour + frameBytes <= bridgeLimits.maxBridgedBytesPerHour
        val bucket =
            bridgeFrameBucket
                ?: TokenBucket(
                    capacity = bridgeLimits.maxBridgedBurst.toDouble(),
                    refillPerSecond = bridgeLimits.maxBridgedFramesPerMinute / 60.0,
                    initialNowMs = nowMs,
                ).also { bridgeFrameBucket = it }
        val allowed = batteryOk && sizeAndBudgetOk && bucket.tryConsume(nowMs)
        if (allowed) {
            bridgeBytesInHour += frameBytes
        }
        return allowed
    }

    public fun reset() {
        peerMessageBuckets.clear()
        peerFragBuckets.clear()
        globalRelayFragBucket = null
        bridgeFrameBucket = null
        bridgeHourWindowStartMs = 0L
        bridgeBytesInHour = 0L
    }

    private companion object {
        const val ONE_HOUR_MS = 3_600_000L
    }
}
