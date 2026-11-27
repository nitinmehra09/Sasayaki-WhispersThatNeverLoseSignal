package com.omnimesh.core.routing

import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.transport.ImpactLevel
import com.omnimesh.core.transport.LatencyClass
import com.omnimesh.core.transport.PrivacyExposure
import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportCategory

/**
 * Phase 3 Cost-Based Multi-Path Policy & Binary Spray-and-Wait DTN Engine (`docs/OmniMesh-Project-Doc.md` §6.4 & §10 Phase 3).
 */
public object CostBasedTransportSelector {
    /**
     * Ranks eligible available transports by combined cost (privacy, battery, latency, metered).
     * Urgent messages select multiple eligible transports simultaneously; normal messages prefer cheapest pipe.
     */
    public fun selectTransports(
        transports: List<Transport>,
        internetMode: InternetMode,
        urgent: Boolean,
        isRelayedThirdParty: Boolean = false,
    ): List<Transport> {
        val eligible =
            transports
                .filter { t ->
                    t.isAvailable.value &&
                        when (t.category) {
                            TransportCategory.INTERNET ->
                                when (internetMode) {
                                    InternetMode.OFF -> false
                                    InternetMode.OWN_MESSAGES -> !isRelayedThirdParty
                                    InternetMode.BRIDGE -> true
                                }

                            else -> true
                        }
                }.sortedBy { scoreCost(it) }

        return if (urgent) eligible else eligible.take(1)
    }

    public fun scoreCost(transport: Transport): Int {
        val c = transport.estimatedCost()
        val privacyScore = if (c.privacyExposure == PrivacyExposure.LOCAL_PROXIMITY) 0 else 50
        val batteryScore =
            when (c.batteryImpact) {
                ImpactLevel.LOW -> 0
                ImpactLevel.MEDIUM -> 15
                ImpactLevel.HIGH -> 35
            }
        val latencyScore =
            when (c.latencyClass) {
                LatencyClass.FAST -> 0
                LatencyClass.MEDIUM -> 10
                LatencyClass.SLOW -> 25
                LatencyClass.DELAYED -> 40
            }
        val meteredScore = if (c.metered) 20 else 0
        return privacyScore + batteryScore + latencyScore + meteredScore
    }
}

/**
 * Binary Spray-and-Wait copy budget tracker (Phase 3 DTN optimization reducing mesh flood load).
 */
public class SprayAndWaitBudget(
    private val initialCopies: Int = 6,
) {
    private val copiesRemaining = LinkedHashMap<Bytes, Int>()

    public fun registerMessage(
        msgId: Bytes,
        copies: Int = initialCopies,
    ) {
        require(copies >= 1) { "Copy budget must be >= 1" }
        copiesRemaining[msgId] = copies
    }

    public fun remainingCopies(msgId: Bytes): Int = copiesRemaining[msgId] ?: 0

    /**
     * When handing off to a non-destination relay, binary spray splits `floor(L / 2)` copies to the relay
     * and retains `ceil(L / 2)`. Once `L == 1`, enters Wait phase (deliver ONLY directly to destination).
     */
    public fun allocateForRelayHandoff(msgId: Bytes): Int {
        val current = copiesRemaining[msgId] ?: 0
        return if (current <= 1) {
            0
        } else {
            val handoff = current / 2
            copiesRemaining[msgId] = current - handoff
            handoff
        }
    }

    public fun markDelivered(msgId: Bytes) {
        copiesRemaining.remove(msgId)
    }
}
