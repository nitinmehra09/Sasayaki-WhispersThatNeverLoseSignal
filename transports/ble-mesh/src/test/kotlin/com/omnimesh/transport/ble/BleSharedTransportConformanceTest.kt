package com.omnimesh.transport.ble

import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportCategory
import com.omnimesh.core.transport.TransportId
import com.omnimesh.core.transport.TransportUnavailabilityReason
import com.omnimesh.simulator.TransportConformanceSuite
import com.omnimesh.simulator.TransportPairHarness
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Executes Person A's shared [TransportConformanceSuite] (`TC-01`..`TC-10`) directly against
 * Person B's [BleMeshTransport] adapter (`B1.2` + `AB1.1`), proving Fake, BLE, and Nostr
 * all satisfy the exact same conformance suite.
 */
class BleSharedTransportConformanceTest {
    private class ConformanceBlePair(
        private val negotiatedMtu: Int = 247,
    ) {
        var listenerA: BleRadioEventListener? = null
        var listenerB: BleRadioEventListener? = null
        var runningA: Boolean = false
        var runningB: Boolean = false
        var permissionMissingOnA: Boolean = false
        var radioDisabledOnA: Boolean = false

        val bridgeA: BleRadioBridge =
            object : BleRadioBridge {
                override fun startRadio(
                    ephemeralAdvertisingId: ByteArray,
                    listener: BleRadioEventListener,
                ): BleRadioStartResult {
                    listenerA = listener
                    return when {
                        permissionMissingOnA -> BleRadioStartResult.PermissionMissing
                        radioDisabledOnA -> BleRadioStartResult.RadioDisabled
                        else -> {
                            runningA = true
                            connectIfBothRunning()
                            BleRadioStartResult.Started
                        }
                    }
                }

                override fun stopRadio() {
                    runningA = false
                    listenerB?.onPeerDisconnected("ble-node-a")
                    listenerA = null
                }

                override suspend fun writeChunk(
                    peerToken: String,
                    chunkBytes: ByteArray,
                ): Boolean {
                    if (!runningA || !runningB || peerToken != "ble-node-b") return false
                    listenerB?.onChunkReceived("ble-node-a", chunkBytes.copyOf())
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
                    listenerA?.onPeerDisconnected("ble-node-b")
                    listenerB = null
                }

                override suspend fun writeChunk(
                    peerToken: String,
                    chunkBytes: ByteArray,
                ): Boolean {
                    if (!runningA || !runningB || peerToken != "ble-node-a") return false
                    listenerA?.onChunkReceived("ble-node-b", chunkBytes.copyOf())
                    return true
                }
            }

        private fun connectIfBothRunning() {
            if (runningA && runningB) {
                listenerA?.onPeerConnected("ble-node-b", negotiatedMtu)
                listenerB?.onPeerConnected("ble-node-a", negotiatedMtu)
            }
        }
    }

    @Test
    fun `BleMeshTransport passes Person A shared TransportConformanceSuite TC-01 through TC-10 at MTU 247`() =
        runBlocking {
            TransportConformanceSuite.runAllCommonChecks(
                scope = this,
                createHarness = {
                    val pair = ConformanceBlePair(negotiatedMtu = 247)
                    val transportA = BleMeshTransport(pair.bridgeA)
                    val transportB = BleMeshTransport(pair.bridgeB)
                    assertEquals(TransportId.BLE, transportA.id)
                    assertEquals(TransportCategory.LOCAL_RADIO, transportA.category)
                    assertEquals(480, transportA.maxPayloadBytes())
                    object : TransportPairHarness {
                        override val nodeA: Transport = transportA
                        override val nodeB: Transport = transportB
                    }
                },
                deliveryTimeoutMs = 3_000L,
            )
        }

    @Test
    fun `BleMeshTransport exposes non-fatal permission and radio unavailable reasons through Transport contract`() =
        runBlocking {
            val pair = ConformanceBlePair(negotiatedMtu = 517)
            val transport = BleMeshTransport(pair.bridgeA)

            pair.permissionMissingOnA = true
            transport.start()
            assertFalse(transport.isAvailable.value)
            assertEquals(TransportUnavailabilityReason.PERMISSION_MISSING, transport.unavailabilityReason.value)

            transport.stop()
            pair.permissionMissingOnA = false
            pair.radioDisabledOnA = true
            transport.start()
            assertFalse(transport.isAvailable.value)
            assertEquals(TransportUnavailabilityReason.RADIO_DISABLED, transport.unavailabilityReason.value)
            transport.stop()
        }
}
