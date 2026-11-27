package com.omnimesh.simulator

import com.omnimesh.core.transport.InboundFrame
import com.omnimesh.core.transport.SendResult
import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Shared harness interface enabling the exact same Transport Conformance Suite (`TC-01`..`TC-10`)
 * to run against Fake (`A1.2`), BLE (`B1.2`), and Nostr (`A1.4`).
 */
public interface TransportPairHarness {
    public val nodeA: Transport
    public val nodeB: Transport

    public suspend fun sendFromAToB(frame: ByteArray): SendResult = nodeA.send(frame, peer = null)

    public suspend fun sendFromBToA(frame: ByteArray): SendResult = nodeB.send(frame, peer = null)

    public suspend fun awaitReady() {}

    public suspend fun tearDown() {
        nodeA.stop()
        nodeB.stop()
    }
}

/**
 * Shared Transport Conformance Test Suite implementing `TC-01`..`TC-10` from `docs/transport-contract.md`.
 * Reusable by Fake, BLE, and Nostr test targets.
 */
public object TransportConformanceSuite {
    public suspend fun runAllCommonChecks(
        scope: CoroutineScope,
        createHarness: suspend () -> TransportPairHarness,
        deliveryTimeoutMs: Long = 5_000L,
    ) {
        tc01InitialStoppedState(createHarness)
        tc02SendWhileStopped(createHarness)
        tc03IdempotentStart(scope, createHarness, deliveryTimeoutMs)
        tc04IdempotentStop(createHarness)
        tc05BinaryFrameFidelity(scope, createHarness, deliveryTimeoutMs)
        tc06BoundsRejection(createHarness)
        tc07Opacity(scope, createHarness, deliveryTimeoutMs)
        tc08ImmediateStopCutoff(scope, createHarness, deliveryTimeoutMs)
        tc09RestartCycle(scope, createHarness, deliveryTimeoutMs)
        tc10BurstHandling(scope, createHarness, deliveryTimeoutMs)
    }

    private suspend fun tc01InitialStoppedState(createHarness: suspend () -> TransportPairHarness) {
        val h = createHarness()
        try {
            check(h.nodeA.state.value == TransportState.STOPPED) { "TC-01: nodeA must start STOPPED" }
            check(!h.nodeA.isAvailable.value) { "TC-01: nodeA must start unavailable" }
            check(
                h.nodeA.connectedPeers.value
                    .isEmpty(),
            ) { "TC-01: nodeA must start with empty peers" }
        } finally {
            h.tearDown()
        }
    }

    private suspend fun tc02SendWhileStopped(createHarness: suspend () -> TransportPairHarness) {
        val h = createHarness()
        try {
            val result = h.nodeA.send(byteArrayOf(0x01, 0x02, 0x03))
            check(result is SendResult.Unavailable) { "TC-02: send while STOPPED must return Unavailable, got $result" }
        } finally {
            h.tearDown()
        }
    }

    private suspend fun tc03IdempotentStart(
        scope: CoroutineScope,
        createHarness: suspend () -> TransportPairHarness,
        timeoutMs: Long,
    ) {
        val h = createHarness()
        val received = mutableListOf<InboundFrame>()
        val job =
            scope.launch(
                start = CoroutineStart.UNDISPATCHED,
            ) { h.nodeB.inboundFrames.collect { received.add(it) } }
        try {
            h.nodeA.start()
            h.nodeA.start()
            h.nodeB.start()
            h.nodeB.start()
            h.awaitReady()
            check(h.nodeA.state.value == TransportState.RUNNING) { "TC-03: nodeA must remain RUNNING" }
            val payload = byteArrayOf(0x10, 0x20, 0x30, 0x40)
            check(h.sendFromAToB(payload) is SendResult.Sent) { "TC-03: send failed after idempotent start" }
            waitForCount(received, 1, timeoutMs)
            delay(100)
            check(received.size == 1) { "TC-03: idempotent start must not duplicate frames (got ${received.size})" }
        } finally {
            job.cancel()
            h.tearDown()
        }
    }

    private suspend fun tc04IdempotentStop(createHarness: suspend () -> TransportPairHarness) {
        val h = createHarness()
        try {
            h.nodeA.stop()
            h.nodeA.start()
            h.nodeA.stop()
            h.nodeA.stop()
            check(h.nodeA.state.value == TransportState.STOPPED) { "TC-04: nodeA must be STOPPED" }
        } finally {
            h.tearDown()
        }
    }

    private suspend fun tc05BinaryFrameFidelity(
        scope: CoroutineScope,
        createHarness: suspend () -> TransportPairHarness,
        timeoutMs: Long,
    ) {
        val h = createHarness()
        val received = mutableListOf<ByteArray>()
        val job =
            scope.launch(
                start = CoroutineStart.UNDISPATCHED,
            ) { h.nodeB.inboundFrames.collect { received.add(it.bytes) } }
        try {
            h.nodeA.start()
            h.nodeB.start()
            h.awaitReady()
            val maxSize = h.nodeA.maxPayloadBytes()
            val samples =
                listOf(
                    byteArrayOf(0x00),
                    ByteArray(32) { i -> if (i % 2 == 0) 0x00 else 0xFF.toByte() },
                    ByteArray(minOf(376, maxSize)) { i -> (i * 31).toByte() },
                    ByteArray(maxSize) { i -> (255 - (i % 256)).toByte() },
                )
            for (sample in samples) {
                val res = h.sendFromAToB(sample)
                check(res is SendResult.Sent) { "TC-05: failed to send size=${sample.size}: $res" }
            }
            waitForBytes(received, samples.size, timeoutMs)
            for (sample in samples) {
                check(received.any { it.contentEquals(sample) }) {
                    "TC-05: binary payload size=${sample.size} not received verbatim"
                }
            }
        } finally {
            job.cancel()
            h.tearDown()
        }
    }

    private suspend fun tc06BoundsRejection(createHarness: suspend () -> TransportPairHarness) {
        val h = createHarness()
        try {
            h.nodeA.start()
            h.nodeB.start()
            h.awaitReady()
            val emptyRes = h.nodeA.send(ByteArray(0))
            check(emptyRes is SendResult.PermanentFailure) { "TC-06: empty frame must return PermanentFailure" }
            val oversizedRes = h.nodeA.send(ByteArray(h.nodeA.maxPayloadBytes() + 1) { 0x42 })
            check(oversizedRes is SendResult.PermanentFailure) { "TC-06: oversized frame must return PermanentFailure" }
        } finally {
            h.tearDown()
        }
    }

    private suspend fun tc07Opacity(
        scope: CoroutineScope,
        createHarness: suspend () -> TransportPairHarness,
        timeoutMs: Long,
    ) {
        val h = createHarness()
        val received = mutableListOf<ByteArray>()
        val job =
            scope.launch(
                start = CoroutineStart.UNDISPATCHED,
            ) { h.nodeB.inboundFrames.collect { received.add(it.bytes) } }
        try {
            h.nodeA.start()
            h.nodeB.start()
            h.awaitReady()
            // Deliberately invalid OmniMesh header (version = 0xFF, arbitrary junk)
            val junk = ByteArray(17) { 0xFF.toByte() }
            check(h.sendFromAToB(junk) is SendResult.Sent) { "TC-07: opaque junk send failed" }
            waitForBytes(received, 1, timeoutMs)
            check(received.first().contentEquals(junk)) { "TC-07: adapter mutated opaque frame" }
        } finally {
            job.cancel()
            h.tearDown()
        }
    }

    private suspend fun tc08ImmediateStopCutoff(
        scope: CoroutineScope,
        createHarness: suspend () -> TransportPairHarness,
        timeoutMs: Long,
    ) {
        val h = createHarness()
        val receivedAtA = mutableListOf<InboundFrame>()
        val job: Job =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                h.nodeA.inboundFrames.collect { receivedAtA.add(it) }
            }
        try {
            h.nodeA.start()
            h.nodeB.start()
            h.awaitReady()
            h.nodeA.stop()
            check(h.nodeA.state.value == TransportState.STOPPED) { "TC-08: nodeA not STOPPED" }
            check(!h.nodeA.isAvailable.value) { "TC-08: nodeA still available after stop" }
            check(h.nodeA.send(byteArrayOf(0x01, 0x02)) is SendResult.Unavailable) {
                "TC-08: send after stop must return Unavailable"
            }
            h.sendFromBToA(byteArrayOf(0x09, 0x08, 0x07))
            delay(minOf(250L, timeoutMs))
            check(receivedAtA.isEmpty()) { "TC-08: stopped nodeA must not emit inbound frames" }
        } finally {
            job.cancel()
            h.tearDown()
        }
    }

    private suspend fun tc09RestartCycle(
        scope: CoroutineScope,
        createHarness: suspend () -> TransportPairHarness,
        timeoutMs: Long,
    ) {
        val h = createHarness()
        try {
            h.nodeA.start()
            h.nodeB.start()
            h.awaitReady()
            val firstPayload = byteArrayOf(0x01, 0xAA.toByte())
            val firstRecv = mutableListOf<ByteArray>()
            val job1 =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    h.nodeB.inboundFrames.collect { firstRecv.add(it.bytes) }
                }
            try {
                check(h.sendFromAToB(firstPayload) is SendResult.Sent) { "TC-09: cycle 1 send failed" }
                waitForBytes(firstRecv, 1, timeoutMs)
                check(firstRecv.first().contentEquals(firstPayload)) { "TC-09: cycle 1 mismatch" }
            } finally {
                job1.cancel()
            }

            h.nodeA.stop()
            h.nodeB.stop()
            h.nodeA.start()
            h.nodeB.start()
            h.awaitReady()

            val secondPayload = byteArrayOf(0x02, 0xBB.toByte())
            val secondRecv = mutableListOf<ByteArray>()
            val job2 =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    h.nodeB.inboundFrames.collect { secondRecv.add(it.bytes) }
                }
            try {
                check(h.sendFromAToB(secondPayload) is SendResult.Sent) { "TC-09: cycle 2 send failed" }
                waitForBytes(secondRecv, 1, timeoutMs)
                check(secondRecv.first().contentEquals(secondPayload)) { "TC-09: cycle 2 mismatch" }
            } finally {
                job2.cancel()
            }
        } finally {
            h.tearDown()
        }
    }

    private suspend fun tc10BurstHandling(
        scope: CoroutineScope,
        createHarness: suspend () -> TransportPairHarness,
        timeoutMs: Long,
    ) {
        val h = createHarness()
        val received = mutableListOf<ByteArray>()
        val job =
            scope.launch(
                start = CoroutineStart.UNDISPATCHED,
            ) { h.nodeB.inboundFrames.collect { received.add(it.bytes) } }
        try {
            h.nodeA.start()
            h.nodeB.start()
            h.awaitReady()
            val burst = (0 until 20).map { i -> byteArrayOf(0x55, i.toByte(), (i * 7).toByte()) }
            var sentCount = 0
            for (frame in burst) {
                val res = h.sendFromAToB(frame)
                if (res is SendResult.Sent) sentCount++
            }
            check(sentCount == 20) { "TC-10: expected 20 Sent results in burst, got $sentCount" }
            waitForBytes(received, 20, timeoutMs)
            check(received.size >= 20) { "TC-10: expected 20 frames received, got ${received.size}" }
        } finally {
            job.cancel()
            h.tearDown()
        }
    }

    private suspend fun waitForCount(
        list: List<InboundFrame>,
        expected: Int,
        timeoutMs: Long,
    ) {
        withTimeout(timeoutMs) {
            while (list.size < expected) {
                delay(10)
            }
        }
    }

    private suspend fun waitForBytes(
        list: List<ByteArray>,
        expected: Int,
        timeoutMs: Long,
    ) {
        withTimeout(timeoutMs) {
            while (list.size < expected) {
                delay(10)
            }
        }
    }
}
