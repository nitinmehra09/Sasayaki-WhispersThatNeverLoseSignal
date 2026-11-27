package com.omnimesh.transport.radio

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioPublicAudioAdapterTest {
    @Test
    fun `defaults to receive-only requires callsign and always rejects encrypted payloads`() =
        runTest {
            val modem =
                object : AcousticRadioModem {
                    override suspend fun modulatePublicFrame(bytes: ByteArray): Boolean = true
                }
            val adapter = RadioPublicAudioAdapter(modem)

            adapter.startReceiveOnly()
            assertTrue(adapter.state.value.receiveOnly)
            assertEquals("PUBLIC, not encrypted", adapter.state.value.bannerText)

            val publicFrame =
                PublicRadioFrame(
                    msgTypeByte = RadioPublicAudioAdapter.PUBLIC_SIGNED_MSG_TYPE,
                    isEncryptedPayload = false,
                    callsign = "VU2OMN",
                    signedPlaintextBytes = "CQ DE VU2OMN SAFE AT SCHOOL".encodeToByteArray(),
                )
            assertTrue(adapter.transmitPublicSigned(publicFrame) is RadioTransmitResult.Rejected)

            assertFalse(adapter.enableLicensedTransmit("NO", confirmedAmateurLicence = true))
            assertFalse(adapter.enableLicensedTransmit("VU2OMN", confirmedAmateurLicence = false))
            assertTrue(adapter.enableLicensedTransmit("VU2OMN", confirmedAmateurLicence = true))

            // Encrypted payloads MUST ALWAYS be rejected even when transmit is authorized!
            val encryptedFrame =
                PublicRadioFrame(
                    msgTypeByte = 0x01,
                    isEncryptedPayload = true,
                    callsign = "VU2OMN",
                    signedPlaintextBytes = ByteArray(64) { 0xEE.toByte() },
                )
            assertTrue(adapter.transmitPublicSigned(encryptedFrame) is RadioTransmitResult.Rejected)

            assertEquals(RadioTransmitResult.TransmittedPublicSigned, adapter.transmitPublicSigned(publicFrame))
        }
}
