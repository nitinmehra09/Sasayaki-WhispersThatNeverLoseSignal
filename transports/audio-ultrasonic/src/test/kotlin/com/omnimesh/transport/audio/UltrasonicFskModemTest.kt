package com.omnimesh.transport.audio

import com.omnimesh.core.compact.TinyAudioFrame
import com.omnimesh.core.compact.TinyAudioFrameCodec
import com.omnimesh.core.compact.TinyAudioFrameType
import com.omnimesh.core.store.Bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class UltrasonicFskModemTest {
    @Test
    fun `Gap 6 UltrasonicFskModem modulates and demodulates 50-byte TinyAudioFrame across noisy PCM channel`() {
        val modem = UltrasonicFskModem()
        val tinyFrame =
            TinyAudioFrame(
                type = TinyAudioFrameType.SHORT_TEXT,
                shortMsgId = Bytes.copyOf(byteArrayOf(0x11, 0x22, 0x33, 0x44)),
                payload = Bytes.copyOf("SAFE AT SCHOOL HALL FP:B271B-60F00-233E8".toByteArray(Charsets.UTF_8)),
            )
        val encodedTiny = TinyAudioFrameCodec.encode(tinyFrame)
        assertEquals(49, encodedTiny.size)

        val pcmSignal = modem.modulateToPcm16(encodedTiny)
        // Simulate real acoustic channel: leading silence + 0.45x attenuation + additive noise
        val rng = Random(42)
        val leadSilence = 1_234
        val tailSilence = 800
        val noisyCapture = ShortArray(leadSilence + pcmSignal.size + tailSilence)
        for (i in noisyCapture.indices) {
            val inSignal = i in leadSilence until (leadSilence + pcmSignal.size)
            val sig = if (inSignal) pcmSignal[i - leadSilence] * 0.45 else 0.0
            val noise = rng.nextInt(-1_200, 1_201)
            noisyCapture[i] = (sig + noise).toInt().coerceIn(-32_767, 32_767).toShort()
        }

        val demodulated = modem.demodulateFromPcm16(noisyCapture)
        assertNotNull("Expected ultrasonic BFSK demodulator to recover frame", demodulated)
        assertArrayEquals(encodedTiny, demodulated)

        val decodedTiny = TinyAudioFrameCodec.decode(requireNotNull(demodulated))
        assertEquals(tinyFrame, decodedTiny)
    }

    @Test
    fun `Gap 6 UltrasonicFskModem rejects pure noise with zero false positives`() {
        val modem = UltrasonicFskModem()
        val rng = Random(99)
        val noiseOnly = ShortArray(44_100) { rng.nextInt(-4_000, 4_001).toShort() }
        assertNull(modem.demodulateFromPcm16(noiseOnly))
    }

    @Test
    fun `UltrasonicFskModem survives inverted polarity, clock drift, and loud low-frequency room hum`() {
        val modem = UltrasonicFskModem()
        val payload = "FP:B271B-60F00-233E8-OK".toByteArray(Charsets.UTF_8)
        val raw = modem.modulateToPcm16(payload)
        // Simulate 0.15% sample-rate drift, inverted mic polarity, 25% attenuation, and loud 220 Hz room hum
        val driftRatio = 1.0015
        val resampledLen = (raw.size / driftRatio).toInt()
        val lead = 1_500
        val capture = ShortArray(lead + resampledLen + 900)
        for (i in capture.indices) {
            val hum = 6_000.0 * sin(2.0 * PI * 220.0 * i / modem.sampleRateHz)
            val srcPos = (i - lead) * driftRatio
            val sig =
                if (i >= lead && srcPos.toInt() in raw.indices) {
                    -raw[srcPos.toInt()] * 0.25
                } else {
                    0.0
                }
            capture[i] = (sig + hum).toInt().coerceIn(-32_767, 32_767).toShort()
        }
        val decoded = modem.demodulateFromPcm16(capture)
        assertNotNull("Expected demodulator to recover frame under drift + hum + polarity flip", decoded)
        assertArrayEquals(payload, decoded)
    }
}
