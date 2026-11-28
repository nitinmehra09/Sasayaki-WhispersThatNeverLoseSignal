package com.omnimesh.transport.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.omnimesh.core.compact.TinyAudioFrameCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin 44.1 kHz near-ultrasonic BFSK acoustic modem (`Phase 4`).
 *
 * Uses Goertzel matched-filter demodulation with a 2-byte sync preamble (`0xAA 0x55`),
 * length byte (`1..64`), payload bytes, and CRC-16 CCITT integrity verification.
 * Default carriers (`17,200 Hz` and `18,400 Hz`) stay inside real phone speaker/mic passbands
 * while remaining near-ultrasonic and click-free via Hann-tapered symbol edges.
 */
public class UltrasonicFskModem(
    public val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    public val freqZeroHz: Double = DEFAULT_FREQ_ZERO_HZ,
    public val freqOneHz: Double = DEFAULT_FREQ_ONE_HZ,
    public val samplesPerBit: Int = DEFAULT_SAMPLES_PER_BIT,
) {
    /**
     * Modulates [payload] (`1..64` bytes) into 16-bit signed PCM audio samples.
     */
    public fun modulateToPcm16(payload: ByteArray): ShortArray {
        require(payload.size in 1..UltrasonicAudioAdapter.MAX_TINY_PAYLOAD_BYTES) {
            "Ultrasonic payload must be 1..${UltrasonicAudioAdapter.MAX_TINY_PAYLOAD_BYTES} bytes"
        }
        val crc = TinyAudioFrameCodec.crc16Ccitt(byteArrayOf(payload.size.toByte()) + payload)
        val framed =
            ByteArray(PREAMBLE.size + 1 + payload.size + 2).apply {
                PREAMBLE.copyInto(this, destinationOffset = 0)
                this[PREAMBLE.size] = payload.size.toByte()
                payload.copyInto(this, destinationOffset = PREAMBLE.size + 1)
                this[PREAMBLE.size + 1 + payload.size] = ((crc ushr 8) and 0xFF).toByte()
                this[PREAMBLE.size + 2 + payload.size] = (crc and 0xFF).toByte()
            }
        val totalBits = framed.size * 8
        val out = ShortArray(totalBits * samplesPerBit)
        var phase = 0.0
        var outIndex = 0
        for (byteVal in framed) {
            val unsigned = byteVal.toInt() and 0xFF
            for (bitPos in 7 downTo 0) {
                val bit = (unsigned ushr bitPos) and 1
                val freq = if (bit == 1) freqOneHz else freqZeroHz
                val step = 2.0 * PI * freq / sampleRateHz
                for (i in 0 until samplesPerBit) {
                    val env = edgeEnvelope(i, samplesPerBit)
                    out[outIndex++] = (sin(phase) * env * AMPLITUDE).toInt().coerceIn(-32_767, 32_767).toShort()
                    phase += step
                    if (phase > 2.0 * PI) phase -= 2.0 * PI
                }
            }
        }
        return out
    }

    /**
     * Scans a 16-bit PCM capture buffer for the BFSK preamble, recovers the frame, and verifies CRC-16.
     */
    public fun demodulateFromPcm16(samples: ShortArray): ByteArray? {
        val minSamples = (PREAMBLE.size + 4) * 8 * samplesPerBit
        if (samples.size < minSamples) return null
        val step = (samplesPerBit / 4).coerceAtLeast(1)
        var offset = 0
        var decoded: ByteArray? = null
        while (offset + minSamples <= samples.size && decoded == null) {
            if (matchesPreambleAt(samples, offset)) {
                decoded = tryDecodeFrameAt(samples, offset)
            }
            offset += step
        }
        return decoded
    }

    /** Computes normalized RMS amplitude (`0.0..1.0`) for ambient noise-floor calibration. */
    public fun measureNoiseRms(samples: ShortArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        for (s in samples) {
            val norm = s.toDouble() / 32_768.0
            sumSq += norm * norm
        }
        return sqrt(sumSq / samples.size).toFloat()
    }

    private fun matchesPreambleAt(
        samples: ShortArray,
        startOffset: Int,
    ): Boolean {
        val b0 = decodeByteAt(samples, startOffset)
        val b1 = decodeByteAt(samples, startOffset + 8 * samplesPerBit)
        return b0 == (PREAMBLE[0].toInt() and 0xFF) && b1 == (PREAMBLE[1].toInt() and 0xFF)
    }

    private fun tryDecodeFrameAt(
        samples: ShortArray,
        startOffset: Int,
    ): ByteArray? {
        val lenOffset = startOffset + PREAMBLE.size * 8 * samplesPerBit
        val payloadLen = decodeByteAt(samples, lenOffset)
        val totalBytes = PREAMBLE.size + 1 + payloadLen + 2
        val validRange =
            payloadLen in 1..UltrasonicAudioAdapter.MAX_TINY_PAYLOAD_BYTES &&
                startOffset + totalBytes * 8 * samplesPerBit <= samples.size
        return if (!validRange) {
            null
        } else {
            val payload = ByteArray(payloadLen)
            for (i in 0 until payloadLen) {
                val byteStart = lenOffset + (1 + i) * 8 * samplesPerBit
                payload[i] = decodeByteAt(samples, byteStart).toByte()
            }
            val crcHi = decodeByteAt(samples, lenOffset + (1 + payloadLen) * 8 * samplesPerBit)
            val crcLo = decodeByteAt(samples, lenOffset + (2 + payloadLen) * 8 * samplesPerBit)
            val receivedCrc = (crcHi shl 8) or crcLo
            val computedCrc = TinyAudioFrameCodec.crc16Ccitt(byteArrayOf(payloadLen.toByte()) + payload)
            payload.takeIf { receivedCrc == computedCrc }
        }
    }

    private fun decodeByteAt(
        samples: ShortArray,
        startOffset: Int,
    ): Int {
        var acc = 0
        for (bitIdx in 0 until 8) {
            val bitStart = startOffset + bitIdx * samplesPerBit
            val e0 = goertzelPower(samples, bitStart, samplesPerBit, freqZeroHz)
            val e1 = goertzelPower(samples, bitStart, samplesPerBit, freqOneHz)
            acc = (acc shl 1) or if (e1 > e0) 1 else 0
        }
        return acc
    }

    private fun goertzelPower(
        samples: ShortArray,
        offset: Int,
        length: Int,
        targetFreqHz: Double,
    ): Double {
        val omega = 2.0 * PI * targetFreqHz / sampleRateHz
        val coeff = 2.0 * cos(omega)
        var sPrev = 0.0
        var sPrev2 = 0.0
        val end = minOf(offset + length, samples.size)
        for (i in offset until end) {
            val s = samples[i].toDouble() + coeff * sPrev - sPrev2
            sPrev2 = sPrev
            sPrev = s
        }
        return sPrev2 * sPrev2 + sPrev * sPrev - coeff * sPrev * sPrev2
    }

    private fun edgeEnvelope(
        index: Int,
        total: Int,
    ): Double {
        val ramp = (total / 10).coerceAtLeast(1)
        return when {
            index < ramp -> 0.5 * (1.0 - cos(PI * index / ramp))
            index >= total - ramp -> 0.5 * (1.0 - cos(PI * (total - 1 - index) / ramp))
            else -> 1.0
        }
    }

    public companion object {
        public const val DEFAULT_SAMPLE_RATE_HZ: Int = 44_100
        public const val DEFAULT_FREQ_ZERO_HZ: Double = 17_200.0
        public const val DEFAULT_FREQ_ONE_HZ: Double = 18_400.0
        public const val DEFAULT_SAMPLES_PER_BIT: Int = 441 // 10 ms/bit (~100 bps)
        private const val AMPLITUDE: Double = 24_000.0
        private val PREAMBLE = byteArrayOf(0xAA.toByte(), 0x55)
    }
}

/**
 * Real Android `AudioTrack` + `AudioRecord` speaker/microphone bridge implementing [UltrasonicModemBridge].
 */
public class AndroidUltrasonicAudioModem(
    context: Context,
    public val modem: UltrasonicFskModem = UltrasonicFskModem(),
) : UltrasonicModemBridge {
    private val appContext: Context = context.applicationContext

    public fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    public fun currentMediaVolumeFraction(): Float {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0.75f
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    override suspend fun emitTonePayload(payload: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val pcm = modem.modulateToPcm16(payload)
                val attrs =
                    AudioAttributes
                        .Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                val format =
                    AudioFormat
                        .Builder()
                        .setSampleRate(modem.sampleRateHz)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                val track =
                    AudioTrack
                        .Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(pcm.size * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                try {
                    track.write(pcm, 0, pcm.size)
                    track.play()
                    val durationMs = (pcm.size * 1_000L / modem.sampleRateHz) + 80L
                    Thread.sleep(durationMs)
                    true
                } finally {
                    runCatching { track.stop() }
                    runCatching { track.release() }
                }
            }.getOrDefault(false)
        }

    /**
     * Captures [listenDurationMs] of microphone PCM audio and attempts to demodulate a tiny payload,
     * returning both the measured ambient [AudioNoiseFloor] and any decoded payload bytes.
     */
    @SuppressLint("MissingPermission")
    public suspend fun listenAndDecode(listenDurationMs: Long = 4_000L): Pair<AudioNoiseFloor, ByteArray?> =
        withContext(Dispatchers.IO) {
            if (!hasRecordAudioPermission()) {
                AudioNoiseFloor.MODERATE_RETRY_LIKELY to null
            } else {
                captureAndDecodeLocked(listenDurationMs)
            }
        }

    @SuppressLint("MissingPermission")
    private fun captureAndDecodeLocked(listenDurationMs: Long): Pair<AudioNoiseFloor, ByteArray?> {
        val sampleCount = ((modem.sampleRateHz * listenDurationMs) / 1_000L).toInt().coerceAtLeast(4_410)
        val minBuf =
            AudioRecord.getMinBufferSize(
                modem.sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val record =
            runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.UNPROCESSED,
                    modem.sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, sampleCount * 2),
                )
            }.getOrNull()
        return if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            AudioNoiseFloor.MODERATE_RETRY_LIKELY to null
        } else {
            val captured = ShortArray(sampleCount)
            try {
                record.startRecording()
                var readTotal = 0
                while (readTotal < sampleCount) {
                    val n = record.read(captured, readTotal, sampleCount - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
            val rms = modem.measureNoiseRms(captured)
            val floor =
                when {
                    rms < 0.08f -> AudioNoiseFloor.QUIET_OPTIMAL
                    rms < 0.25f -> AudioNoiseFloor.MODERATE_RETRY_LIKELY
                    else -> AudioNoiseFloor.TOO_NOISY
                }
            floor to modem.demodulateFromPcm16(captured)
        }
    }
}
