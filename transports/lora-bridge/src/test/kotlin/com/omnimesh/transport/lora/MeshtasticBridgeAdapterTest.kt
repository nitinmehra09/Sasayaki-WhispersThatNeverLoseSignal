package com.omnimesh.transport.lora

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshtasticBridgeAdapterTest {
    @Test
    fun `blocks transmit until node paired and region selected and enforces 200B cap`() =
        runTest {
            val sent = mutableListOf<ByteArray>()
            val bridge =
                object : MeshtasticLinkBridge {
                    override suspend fun sendPrivateAppPacket(encryptedPacket: ByteArray): Boolean {
                        sent += encryptedPacket
                        return true
                    }
                }
            val adapter = MeshtasticBridgeAdapter(bridge)

            assertTrue(adapter.sendEncryptedPacket(ByteArray(100) { 1 }) is LoraSendResult.Rejected)

            adapter.pairNode("Heltec-V3", LoraLinkMedium.BLUETOOTH_LE)
            // Still blocked when region == UNSET
            assertTrue(adapter.sendEncryptedPacket(ByteArray(100) { 1 }) is LoraSendResult.Rejected)

            adapter.selectRegion(LoraRegion.IN_865)
            // Oversize (> 200B) blocked
            assertTrue(adapter.sendEncryptedPacket(ByteArray(201) { 1 }) is LoraSendResult.Rejected)

            assertEquals(LoraSendResult.QueuedToRadio, adapter.sendEncryptedPacket(ByteArray(180) { 7 }))
            assertEquals(1, sent.size)

            adapter.updateTelemetry(
                rssiDbm = -98,
                snrDb = 6.5f,
                channelUtilizationPercent = 12f,
                airtimeUtilizationPercent = 9f,
            )
            assertTrue(adapter.status.value.isAirtimeWarningActive)
            adapter.updateTelemetry(
                rssiDbm = -98,
                snrDb = 6.5f,
                channelUtilizationPercent = 4f,
                airtimeUtilizationPercent = 2f,
            )
            assertFalse(adapter.status.value.isAirtimeWarningActive)
        }
}
