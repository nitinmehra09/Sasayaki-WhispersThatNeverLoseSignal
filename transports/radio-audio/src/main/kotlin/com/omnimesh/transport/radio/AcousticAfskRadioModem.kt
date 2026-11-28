package com.omnimesh.transport.radio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.omnimesh.core.compact.TinyAudioFrameCodec
import com.omnimesh.core.publicmode.AmateurRadioPublicCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-Kotlin Bell 202 AFSK-1200 (1,200 Hz Mark / 2,200 Hz Space, 44.1 kHz PCM16) + KISS TNC
 * (`0xC0` FEND / `0xDB` FESC) acoustic modem for Phase 6 receive-first amateur radio public mode.
 *
 * Tuned for real phone speaker/mic + radio audio cables:
 * - 600 baud (`73` samples/bit) transmits a ~155 B signed beacon in ~2.1 s (comfortably inside 8 s listen window).
 * - Prepends a 180 ms Mark AGC wake-up lead-in tone before sync preamble `0x7E 0x80`.
 * - Tracks per-byte symbol timing offset (±2 samples) to prevent clock-drift bit slip on long frames.
 * - Strictly enforces [AmateurRadioPublicCodec.rejectEncryptedFrame] before modulating any frame.
 */
public class AcousticAfskRadioModem(
    public val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    public val markFreqHz: Double = MARK_FREQ_HZ,
    public val spaceFreqHz: Double = SPACE_FREQ_HZ,
    public val samplesPerBit: Int = DEFAULT_SAMPLES_PER_BIT,
) {
    /**
     * Wraps [publicFrameBytes] in KISS framing (`FEND + 0x00 + escaped(len + payload + crc16) + FEND`).
     */
    public fun encodeKissFrame(publicFrameBytes: ByteArray): ByteArray {
        AmateurRadioPublicCodec.rejectEncryptedFrame(publicFrameBytes)
        val crc = TinyAudioFrameCodec.crc16Ccitt(publicFrameBytes)
        val inner =
            ByteArray(2 + publicFrameBytes.size + 2).apply {
                this[0] = ((publicFrameBytes.size ushr 8) and 0xFF).toByte()
                this[1] = (publicFrameBytes.size and 0xFF).toByte()
                publicFrameBytes.copyInto(this, destinationOffset = 2)
                this[2 + publicFrameBytes.size] = ((crc ushr 8) and 0xFF).toByte()
                this[3 + publicFrameBytes.size] = (crc and 0xFF).toByte()
            }
        val out = ByteArrayOutputStream()
        out.write(KISS_FEND)
        out.write(0x00)
        for (b in inner) {
            when (b.toInt() and 0xFF) {
                KISS_FEND -> {
                    out.write(KISS_FESC)
                    out.write(KISS_TFEND)
                }
                KISS_FESC -> {
                    out.write(KISS_FESC)
                    out.write(KISS_TFESC)
                }
                else -> out.write(b.toInt() and 0xFF)
            }
        }
        out.write(KISS_FEND)
        return out.toByteArray()
    }

    /**
     * Extracts and CRC-16 verifies a raw payload from a KISS TNC byte frame.
     */
    public fun decodeKissFrame(kissBytes: ByteArray): ByteArray? {
        val start = kissBytes.indexOfFirst { (it.toInt() and 0xFF) == KISS_FEND }
        val end = kissBytes.indexOfLast { (it.toInt() and 0xFF) == KISS_FEND }
        val unescaped = if (start >= 0 && end > start + 2) unescapeKiss(kissBytes, start + 2, end) else null
        return unescaped?.let(::verifyUnescapedKissPayload)
    }

    private fun verifyUnescapedKissPayload(unescaped: ByteArray): ByteArray? {
        val declaredLen =
            if (unescaped.size >= 5) {
                ((unescaped[0].toInt() and 0xFF) shl 8) or (unescaped[1].toInt() and 0xFF)
            } else {
                -1
            }
        val valid =
            declaredLen in 1..RadioPublicAudioAdapter.MAX_PUBLIC_FRAME_BYTES &&
                unescaped.size == declaredLen + 4
        return if (!valid) {
            null
        } else {
            val payload = unescaped.copyOfRange(2, 2 + declaredLen)
            val rxCrc =
                ((unescaped[2 + declaredLen].toInt() and 0xFF) shl 8) or
                    (unescaped[3 + declaredLen].toInt() and 0xFF)
            payload.takeIf { TinyAudioFrameCodec.crc16Ccitt(it) == rxCrc }
        }
    }

    /**
     * Modulates a signed-only public radio frame (rejecting encrypted frames) to 44.1 kHz Bell 202 AFSK PCM16.
     */
    public fun modulateToPcm16(publicFrameBytes: ByteArray): ShortArray {
        AmateurRadioPublicCodec.rejectEncryptedFrame(publicFrameBytes)
        return modulateRawFrameUncheckedForTesting(publicFrameBytes)
    }

    internal fun modulateRawFrameUncheckedForTesting(rawPayload: ByteArray): ShortArray {
        val crc = TinyAudioFrameCodec.crc16Ccitt(rawPayload)
        val framed =
            ByteArray(PREAMBLE.size + 2 + rawPayload.size + 2).apply {
                PREAMBLE.copyInto(this, destinationOffset = 0)
                this[PREAMBLE.size] = ((rawPayload.size ushr 8) and 0xFF).toByte()
                this[PREAMBLE.size + 1] = (rawPayload.size and 0xFF).toByte()
                rawPayload.copyInto(this, destinationOffset = PREAMBLE.size + 2)
                this[PREAMBLE.size + 2 + rawPayload.size] = ((crc ushr 8) and 0xFF).toByte()
                this[PREAMBLE.size + 3 + rawPayload.size] = (crc and 0xFF).toByte()
            }
        val leadInSamples = (sampleRateHz * LEAD_IN_MS) / 1_000
        val out = ShortArray(leadInSamples + framed.size * 8 * samplesPerBit)
        var phase = 0.0
        var idx = 0
        val leadStep = 2.0 * PI * markFreqHz / sampleRateHz
        repeat(leadInSamples) {
            out[idx++] = (sin(phase) * AMPLITUDE).toInt().coerceIn(-32_767, 32_767).toShort()
            phase += leadStep
            if (phase > 2.0 * PI) phase -= 2.0 * PI
        }
        for (b in framed) {
            val u = b.toInt() and 0xFF
            for (bitPos in 7 downTo 0) {
                val freq = if (((u ushr bitPos) and 1) == 1) markFreqHz else spaceFreqHz
                val step = 2.0 * PI * freq / sampleRateHz
                repeat(samplesPerBit) {
                    out[idx++] = (sin(phase) * AMPLITUDE).toInt().coerceIn(-32_767, 32_767).toShort()
                    phase += step
                    if (phase > 2.0 * PI) phase -= 2.0 * PI
                }
            }
        }
        return out
    }

    /**
     * Scans PCM16 audio captured from a radio speaker / audio cable for an AFSK frame and verifies CRC-16.
     */
    public fun demodulateFromPcm16(samples: ShortArray): ByteArray? {
        val minSamples = (PREAMBLE.size + 5) * 8 * samplesPerBit
        if (samples.size < minSamples) return null
        val step = (samplesPerBit / 6).coerceAtLeast(1)
        var offset = 0
        var recovered: ByteArray? = null
        while (offset + minSamples <= samples.size && recovered == null) {
            if (matchesPreambleAt(samples, offset)) {
                recovered = tryDecodeAt(samples, offset)
            }
            offset += step
        }
        return recovered
    }

    private fun matchesPreambleAt(
        samples: ShortArray,
        offset: Int,
    ): Boolean {
        val b0 = decodeByteAt(samples, offset)
        val b1 = decodeByteAt(samples, offset + 8 * samplesPerBit)
        return b0 == (PREAMBLE[0].toInt() and 0xFF) && b1 == (PREAMBLE[1].toInt() and 0xFF)
    }

    private fun tryDecodeAt(
        samples: ShortArray,
        offset: Int,
    ): ByteArray? {
        val refinedStart = refineTimingOffset(samples, offset)
        val lenOff = refinedStart + PREAMBLE.size * 8 * samplesPerBit
        val lenHi = decodeByteAt(samples, lenOff)
        val lenLo = decodeByteAt(samples, lenOff + 8 * samplesPerBit)
        val payloadLen = (lenHi shl 8) or lenLo
        val totalBytes = PREAMBLE.size + 2 + payloadLen + 2
        val inBounds =
            payloadLen in 1..RadioPublicAudioAdapter.MAX_PUBLIC_FRAME_BYTES &&
                refinedStart + totalBytes * 8 * samplesPerBit + TIMING_SEARCH_RADIUS <= samples.size
        return if (!inBounds) {
            null
        } else {
            decodeTrackedPayload(samples, lenOff + 16 * samplesPerBit, payloadLen)
        }
    }

    private fun decodeTrackedPayload(
        samples: ShortArray,
        firstPayloadOffset: Int,
        payloadLen: Int,
    ): ByteArray? {
        var cursor = firstPayloadOffset
        val payload = ByteArray(payloadLen)
        for (i in 0 until payloadLen) {
            cursor = nudgeByteCursor(samples, cursor)
            payload[i] = decodeByteAt(samples, cursor).toByte()
            cursor += 8 * samplesPerBit
        }
        val crcHi = decodeByteAt(samples, cursor)
        val crcLo = decodeByteAt(samples, cursor + 8 * samplesPerBit)
        val rxCrc = (crcHi shl 8) or crcLo
        return payload.takeIf { TinyAudioFrameCodec.crc16Ccitt(it) == rxCrc }
    }

    private fun refineTimingOffset(
        samples: ShortArray,
        roughOffset: Int,
    ): Int {
        var bestOffset = roughOffset
        var bestScore = -1.0
        val lo = (roughOffset - TIMING_SEARCH_RADIUS).coerceAtLeast(0)
        val hi = (roughOffset + TIMING_SEARCH_RADIUS).coerceAtMost(samples.size - 16 * samplesPerBit)
        for (candidate in lo..hi step 2) {
            if (matchesPreambleAt(samples, candidate)) {
                val score = byteConfidence(samples, candidate) + byteConfidence(samples, candidate + 8 * samplesPerBit)
                if (score > bestScore) {
                    bestScore = score
                    bestOffset = candidate
                }
            }
        }
        return bestOffset
    }

    private fun nudgeByteCursor(
        samples: ShortArray,
        cursor: Int,
    ): Int {
        var best = cursor
        var bestScore = byteConfidence(samples, cursor)
        for (delta in listOf(-2, 2)) {
            val cand = cursor + delta
            if (cand >= 0 && cand + 8 * samplesPerBit <= samples.size) {
                val score = byteConfidence(samples, cand)
                if (score > bestScore * 1.08) {
                    bestScore = score
                    best = cand
                }
            }
        }
        return best
    }

    private fun byteConfidence(
        samples: ShortArray,
        offset: Int,
    ): Double {
        var total = 0.0
        for (bit in 0 until 8) {
            val start = offset + bit * samplesPerBit
            val mark = goertzelPower(samples, start, samplesPerBit, markFreqHz)
            val space = goertzelPower(samples, start, samplesPerBit, spaceFreqHz)
            total += abs(mark - space) / (mark + space + 1.0)
        }
        return total
    }

    private fun decodeByteAt(
        samples: ShortArray,
        offset: Int,
    ): Int {
        var acc = 0
        for (bit in 0 until 8) {
            val start = offset + bit * samplesPerBit
            val mark = goertzelPower(samples, start, samplesPerBit, markFreqHz)
            val space = goertzelPower(samples, start, samplesPerBit, spaceFreqHz)
            acc = (acc shl 1) or if (mark > space) 1 else 0
        }
        return acc
    }

    private fun goertzelPower(
        samples: ShortArray,
        offset: Int,
        length: Int,
        freqHz: Double,
    ): Double {
        val coeff = 2.0 * cos(2.0 * PI * freqHz / sampleRateHz)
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

    private fun unescapeKiss(
        bytes: ByteArray,
        start: Int,
        end: Int,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        var i = start
        var valid = true
        while (i < end && valid) {
            val cur = bytes[i].toInt() and 0xFF
            if (cur == KISS_FESC) {
                if (i + 1 >= end) {
                    valid = false
                } else {
                    when (bytes[i + 1].toInt() and 0xFF) {
                        KISS_TFEND -> out.write(KISS_FEND)
                        KISS_TFESC -> out.write(KISS_FESC)
                        else -> valid = false
                    }
                    i += 2
                }
            } else {
                out.write(cur)
                i += 1
            }
        }
        return if (valid) out.toByteArray() else null
    }

    public companion object {
        public const val DEFAULT_SAMPLE_RATE_HZ: Int = 44_100
        public const val MARK_FREQ_HZ: Double = 1_200.0
        public const val SPACE_FREQ_HZ: Double = 2_200.0
        public const val DEFAULT_SAMPLES_PER_BIT: Int = 73 // ~604 baud AFSK (~2.1s per signed beacon)
        private const val LEAD_IN_MS: Int = 180
        private const val TIMING_SEARCH_RADIUS: Int = 12
        private const val AMPLITUDE: Double = 24_000.0
        private const val KISS_FEND: Int = 0xC0
        private const val KISS_FESC: Int = 0xDB
        private const val KISS_TFEND: Int = 0xDC
        private const val KISS_TFESC: Int = 0xDD
        private val PREAMBLE = byteArrayOf(0x7E, 0x80.toByte())
    }
}

/**
 * Real Android `AudioTrack`/`AudioRecord` speaker/microphone implementation of [AcousticRadioModem]
 * for Phase 6 receive-first amateur radio public mode.
 */
public class AndroidAcousticRadioModem(
    context: Context,
    public val modem: AcousticAfskRadioModem = AcousticAfskRadioModem(),
) : AcousticRadioModem {
    private val appContext: Context = context.applicationContext

    public fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    override suspend fun modulatePublicFrame(bytes: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val pcm = modem.modulateToPcm16(bytes)
                val attrs =
                    AudioAttributes
                        .Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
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
                    Thread.sleep((pcm.size * 1_000L / modem.sampleRateHz) + 120L)
                    true
                } finally {
                    runCatching { track.stop() }
                    runCatching { track.release() }
                }
            }.getOrDefault(false)
        }

    @SuppressLint("MissingPermission")
    public suspend fun listenAndDemodulateOnce(durationMs: Long = 8_000L): ByteArray? =
        withContext(Dispatchers.IO) {
            if (!hasRecordAudioPermission()) {
                null
            } else {
                captureAndDemodulate(durationMs)
            }
        }

    @SuppressLint("MissingPermission")
    private fun captureAndDemodulate(durationMs: Long): ByteArray? {
        val sampleCount = ((modem.sampleRateHz * durationMs) / 1_000L).toInt().coerceAtLeast(4_410)
        val minBuf =
            AudioRecord.getMinBufferSize(
                modem.sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val record =
            runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    modem.sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, modem.sampleRateHz),
                )
            }.getOrNull()
        return if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            null
        } else {
            val captured = ShortArray(sampleCount)
            try {
                record.startRecording()
                var readTotal = 0
                while (readTotal < sampleCount) {
                    val n = record.read(captured, readTotal, minOf(4_096, sampleCount - readTotal))
                    if (n <= 0) break
                    readTotal += n
                }
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
            modem.demodulateFromPcm16(captured)
        }
    }
}
