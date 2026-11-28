package com.omnimesh.transport.lora

import com.omnimesh.core.transport.SendResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoraProtobufAndTransportTest {
    @Test
    fun `Gap 7 Meshtastic protobuf ToRadio and USB framing preserve 200B encrypted packets`() {
        val opaqueEncrypted = ByteArray(200) { idx -> ((idx * 13 + 7) and 0xFF).toByte() }
        val proto = MeshtasticProtobufCodec.encodeToRadioPrivateApp(opaqueEncrypted, hopLimit = 3)
        val usbFramed = MeshtasticProtobufCodec.wrapUsbSerialFrame(proto)
        val unwrapped = requireNotNull(MeshtasticProtobufCodec.unwrapUsbSerialFrame(usbFramed))
        val extracted = requireNotNull(MeshtasticProtobufCodec.decodePrivateAppPayload(unwrapped))
        assertArrayEquals(opaqueEncrypted, extracted)
    }

    @Test
    fun `Gap 7 LoraMeshTransport segments 408B frame into 200B LoRa packets and reassembles`(): Unit =
        runBlocking {
            val capturedPackets = mutableListOf<ByteArray>()
            lateinit var rxTransport: LoraMeshTransport
            val txAdapter =
                MeshtasticBridgeAdapter(
                    object : MeshtasticLinkBridge {
                        override suspend fun sendPrivateAppPacket(encryptedPacket: ByteArray): Boolean {
                            assertTrue(
                                "Every over-the-air LoRa packet MUST be <= 200 B",
                                encryptedPacket.size <= MeshtasticBridgeAdapter.MAX_LORA_PACKET_BYTES,
                            )
                            val proto = MeshtasticProtobufCodec.encodeToRadioPrivateApp(encryptedPacket)
                            val decoded = requireNotNull(MeshtasticProtobufCodec.decodePrivateAppPayload(proto))
                            capturedPackets += decoded
                            rxTransport.onInboundLoraPacket(decoded, peerHint = "lora-node-a")
                            return true
                        }
                    },
                )
            val rxAdapter =
                MeshtasticBridgeAdapter(
                    object : MeshtasticLinkBridge {
                        override suspend fun sendPrivateAppPacket(encryptedPacket: ByteArray): Boolean = true
                    },
                )
            val txTransport = LoraMeshTransport(txAdapter)
            rxTransport = LoraMeshTransport(rxAdapter)
            txTransport.start()
            rxTransport.start()

            // Without region / pairing, LoRa transport MUST refuse sends cleanly
            val sample408 = ByteArray(408) { idx -> (idx * 29 and 0xFF).toByte() }
            assertEquals(SendResult.Unavailable, txTransport.send(sample408))

            txAdapter.pairNode("Heltec-V3-A", LoraLinkMedium.USB_OTG)
            txAdapter.selectRegion(LoraRegion.IN_865)
            rxAdapter.pairNode("Heltec-V3-B", LoraLinkMedium.BLUETOOTH_LE)
            rxAdapter.selectRegion(LoraRegion.IN_865)
            txTransport.syncStatus()
            rxTransport.syncStatus()

            var receivedBytes: ByteArray? = null
            val collector =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    receivedBytes = withTimeout(2_000L) { rxTransport.inboundFrames.first().bytes }
                }
            assertEquals(SendResult.Sent, txTransport.send(sample408))
            collector.join()

            assertEquals(3, capturedPackets.size)
            assertArrayEquals(sample408, receivedBytes)
            Unit
        }
}
