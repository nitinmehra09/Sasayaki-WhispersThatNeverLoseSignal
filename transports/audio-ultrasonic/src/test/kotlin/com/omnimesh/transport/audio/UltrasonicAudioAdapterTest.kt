package com.omnimesh.transport.audio

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UltrasonicAudioAdapterTest {
    @Test
    fun `enforces tiny payload cap volume check noise check and retries`() =
        runTest {
            var attempts = 0
            val flakyModem =
                object : UltrasonicModemBridge {
                    override suspend fun emitTonePayload(payload: ByteArray): Boolean {
                        attempts += 1
                        return attempts >= 2
                    }
                }
            val adapter = UltrasonicAudioAdapter(flakyModem)
            assertTrue(adapter.calibration.value.isExperimental)

            // Reject > 64B
            assertTrue(adapter.sendTinyPayload(ByteArray(65) { 1 }) is AudioSendResult.Rejected)

            // Reject low volume
            adapter.updateCalibration(volumeFraction = 0.2f, AudioNoiseFloor.QUIET_OPTIMAL, micPermissionGranted = true)
            assertTrue(adapter.sendTinyPayload(ByteArray(50) { 1 }) is AudioSendResult.Rejected)

            // Succeeds on retry #2 when quiet and volume >= 50%
            adapter.updateCalibration(volumeFraction = 0.8f, AudioNoiseFloor.QUIET_OPTIMAL, micPermissionGranted = true)
            val result = adapter.sendTinyPayload(ByteArray(50) { 0x2A })
            assertEquals(AudioSendResult.Transmitted(attemptsUsed = 2), result)
        }
}
