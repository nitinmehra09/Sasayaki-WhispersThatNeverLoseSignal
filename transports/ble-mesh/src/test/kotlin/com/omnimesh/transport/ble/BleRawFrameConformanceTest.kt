package com.omnimesh.transport.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared BLE Raw-Frame Conformance Suite (`B1.2`) exercising `TC-01`..`TC-10`
 * from `docs/transport-contract.md` plus non-fatal Android permission/radio degradation.
 */
class BleRawFrameConformanceTest {
    private class InMemoryBlePair(
        private val negotiatedMtu: Int = 247,
    ) {
        var listenerA: BleRadioEventListener? = null
        var listenerB: BleRadioEventListener? = null
        var runningA: Boolean = false
        var runningB: Boolean = false
        var transmittedChunksFromA: Int = 0
        var simulatePermissionMissingOnA: Boolean = false
        var simulateRadioOffOnA: Boolean = false

        val bridgeA: BleRadioBridge =
            object : BleRadioBridge {
                override fun startRadio(
                    ephemeralAdvertisingId: ByteArray,
                    listener: BleRadioEventListener,
                ): BleRadioStartResult {
                    listenerA = listener
                    return when {
                        simulatePermissionMissingOnA -> BleRadioStartResult.PermissionMissing
                        simulateRadioOffOnA -> BleRadioStartResult.RadioDisabled
                        else -> {
                            runningA = true
                            connectIfBothRunning()
                            BleRadioStartResult.Started
                        }
                    }
                }

                override fun stopRadio() {
                    runningA = false
                    listenerB?.onPeerDisconnected("peer-a")
                    listenerA = null
                }

                override suspend fun writeChunk(
                    peerToken: String,
                    chunkBytes: ByteArray,
                ): Boolean {
                    if (!runningA || !runningB || peerToken != "peer-b") return false
                    transmittedChunksFromA += 1
                    listenerB?.onChunkReceived("peer-a", chunkBytes.copyOf())
                    return true
                }
            }

        val bridgeB: BleRadioBridge =
            object : BleRadioBridge {
                override fun startRadio(
                    ephemeralAdvertisingId: ByteArray,
                    listener: BleRadioEventListener,
                ): BleRadioStartResult {
                    listenerB = listener
                    runningB = true
                    connectIfBothRunning()
                    return BleRadioStartResult.Started
                }

                override fun stopRadio() {
                    runningB = false
                    listenerA?.onPeerDisconnected("peer-b")
                    listenerB = null
                }

                override suspend fun writeChunk(
                    peerToken: String,
                    chunkBytes: ByteArray,
                ): Boolean {
                    if (!runningA || !runningB || peerToken != "peer-a") return false
                    listenerA?.onChunkReceived("peer-b", chunkBytes.copyOf())
                    return true
                }
            }

        fun connectIfBothRunning() {
            if (runningA && runningB) {
                listenerA?.onPeerConnected("peer-b", negotiatedMtu)
                listenerB?.onPeerConnected("peer-a", negotiatedMtu)
            }
        }
    }

    @Test
    fun `TC-01 and TC-02 initial stopped state rejects sends with zero transmissions`() =
        runTest {
            val pair = InMemoryBlePair()
            val nodeA = BleRawFrameEngine(pair.bridgeA)

            assertEquals(BleEngineState.STOPPED, nodeA.state.value)
            assertFalse(nodeA.isAvailable.value)
            assertEquals(BleUnavailabilityReason.STOPPED, nodeA.unavailabilityReason.value)
            assertTrue(nodeA.connectedPeers.value.isEmpty())

            assertEquals(BleSendOutcome.Unavailable, nodeA.send(byteArrayOf(1, 2, 3)))
            assertEquals(0, pair.transmittedChunksFromA)
        }

    @Test
    fun `TC-03 and TC-04 idempotent start and stop do not throw or duplicate emissions`() =
        runTest {
            val pair = InMemoryBlePair()
            val nodeA = BleRawFrameEngine(pair.bridgeA)
            val nodeB = BleRawFrameEngine(pair.bridgeB)

            nodeA.stop()
            nodeA.start()
            nodeA.start()
            nodeB.start()
            nodeB.start()

            assertEquals(BleEngineState.RUNNING, nodeA.state.value)
            assertTrue(nodeA.isAvailable.value)

            val received =
                async(start = CoroutineStart.UNDISPATCHED) { withTimeout(1_000L) { nodeB.inboundFrames.first() } }
            assertEquals(BleSendOutcome.Sent, nodeA.send(byteArrayOf(0x01, 0x02, 0x03)))
            assertArrayEquals(byteArrayOf(0x01, 0x02, 0x03), received.await().bytes)

            nodeA.stop()
            nodeA.stop()
            assertEquals(BleEngineState.STOPPED, nodeA.state.value)
        }

    @Test
    fun `TC-05 TC-06 TC-07 binary fidelity across 1B 32B 232B 480B bounds rejection and opacity`() =
        runTest {
            // Exercise sub-MTU segmentation (MTU 247 carrying 480B frames)
            val pair = InMemoryBlePair(negotiatedMtu = 247)
            val nodeA = BleRawFrameEngine(pair.bridgeA)
            val nodeB = BleRawFrameEngine(pair.bridgeB)
            nodeA.start()
            nodeB.start()

            // TC-06: bounds rejection
            assertTrue(nodeA.send(ByteArray(0)) is BleSendOutcome.PermanentFailure)
            assertTrue(nodeA.send(ByteArray(481)) is BleSendOutcome.PermanentFailure)
            assertEquals(0, pair.transmittedChunksFromA)

            // TC-05 & TC-07: arbitrary non-OmniMesh opaque frames (0x00, 0xFF, 1B, 32B, 232B, 480B)
            val testPayloads =
                listOf(
                    byteArrayOf(0x00),
                    ByteArray(32) { 0xFF.toByte() },
                    ByteArray(232) { (it * 7).toByte() },
                    ByteArray(480) { (255 - (it % 256)).toByte() },
                )
            val collected =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(2_000L) { nodeB.inboundFrames.take(testPayloads.size).toList() }
                }
            testPayloads.forEach { frame ->
                assertEquals(BleSendOutcome.Sent, nodeA.send(frame, peerToken = "peer-b"))
            }
            val received = collected.await()
            assertEquals(testPayloads.size, received.size)
            testPayloads.indices.forEach { index ->
                assertArrayEquals(testPayloads[index], received[index].bytes)
            }
        }

    @Test
    fun `TC-08 and TC-09 immediate stop cutoff and clean restart cycle`() =
        runTest {
            val pair = InMemoryBlePair()
            val nodeA = BleRawFrameEngine(pair.bridgeA)
            val nodeB = BleRawFrameEngine(pair.bridgeB)
            nodeA.start()
            nodeB.start()

            nodeA.stop()
            assertEquals(BleEngineState.STOPPED, nodeA.state.value)
            assertFalse(nodeA.isAvailable.value)
            assertEquals(BleSendOutcome.Unavailable, nodeA.send(byteArrayOf(0x42)))
            assertEquals(BleSendOutcome.Unavailable, nodeB.send(byteArrayOf(0x99.toByte())))

            // Restart cycle
            nodeA.start()
            assertTrue(nodeA.isAvailable.value)
            val received = CompletableDeferred<ByteArray>()
            val job =
                async(start = CoroutineStart.UNDISPATCHED) { received.complete(nodeB.inboundFrames.first().bytes) }
            assertEquals(BleSendOutcome.Sent, nodeA.send(byteArrayOf(0x0A, 0x0B)))
            assertArrayEquals(byteArrayOf(0x0A, 0x0B), withTimeout(1_000L) { received.await() })
            job.await()
        }

    @Test
    fun `TC-10 burst handling and T-19 per-peer rate cap plus non-fatal permission handling`() =
        runTest {
            var fakeNowMs = 10_000L
            val pair = InMemoryBlePair(negotiatedMtu = 517)
            val nodeA = BleRawFrameEngine(pair.bridgeA, monotonicClockMs = { fakeNowMs })
            val nodeB =
                BleRawFrameEngine(
                    pair.bridgeB,
                    peerRegistry = BleEphemeralPeerRegistry(maxFramesPerSecondPerPeer = 5),
                    monotonicClockMs = { fakeNowMs },
                )
            nodeA.start()
            nodeB.start()

            // Send 20 frames in a rapid burst; all sends succeed deterministically without deadlocking
            val firstFive =
                async(
                    start = CoroutineStart.UNDISPATCHED,
                ) { withTimeout(1_000L) { nodeB.inboundFrames.take(5).toList() } }
            repeat(20) { idx ->
                assertEquals(BleSendOutcome.Sent, nodeA.send(byteArrayOf(idx.toByte(), 0x55)))
            }
            assertEquals(5, firstFive.await().size)

            // Non-fatal permission & radio degradation + automatic recovery via refreshRadioIfNeeded()
            nodeA.stop()
            pair.simulatePermissionMissingOnA = true
            nodeA.start()
            assertFalse(nodeA.isAvailable.value)
            assertEquals(BleUnavailabilityReason.PERMISSION_MISSING, nodeA.unavailabilityReason.value)

            pair.simulatePermissionMissingOnA = false
            nodeA.refreshRadioIfNeeded()
            assertTrue(nodeA.isAvailable.value)
            assertEquals(BleUnavailabilityReason.NONE, nodeA.unavailabilityReason.value)

            nodeA.stop()
            pair.simulateRadioOffOnA = true
            nodeA.start()
            assertFalse(nodeA.isAvailable.value)
            assertEquals(BleUnavailabilityReason.RADIO_DISABLED, nodeA.unavailabilityReason.value)

            pair.simulateRadioOffOnA = false
            nodeA.refreshRadioIfNeeded()
            assertTrue(nodeA.isAvailable.value)
        }
}
