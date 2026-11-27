package com.omnimesh.transport.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public enum class AudioNoiseFloor {
    QUIET_OPTIMAL,
    MODERATE_RETRY_LIKELY,
    TOO_NOISY,
}

public data class AudioCalibrationStatus(
    val isExperimental: Boolean = true,
    val volumeFraction: Float = 0.75f,
    val noiseFloor: AudioNoiseFloor = AudioNoiseFloor.QUIET_OPTIMAL,
    val micPermissionGranted: Boolean = false,
) {
    public val isVolumeAdequate: Boolean
        get() = volumeFraction >= MIN_RECOMMENDED_VOLUME

    public companion object {
        public const val MIN_RECOMMENDED_VOLUME: Float = 0.50f
    }
}

public sealed interface AudioSendResult {
    public data class Transmitted(
        val attemptsUsed: Int,
    ) : AudioSendResult

    public data class Rejected(
        val reason: String,
    ) : AudioSendResult
}

/**
 * Pluggable data-over-sound modem bridge (e.g., `ggwave` JNI integration in Phase 4).
 */
public interface UltrasonicModemBridge {
    public suspend fun emitTonePayload(payload: ByteArray): Boolean
}

/**
 * Phase 4 Experimental Ultrasonic Audio Hop adapter (`OmniMesh-Project-Doc.md` Phase 4).
 * Enforces tiny-payload bounds (~50–64 B), volume/noise checks, retry tuning, and explicit
 * experimental UI labeling.
 */
public class UltrasonicAudioAdapter(
    private val modemBridge: UltrasonicModemBridge,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
) {
    private val _calibration = MutableStateFlow(AudioCalibrationStatus())
    public val calibration: StateFlow<AudioCalibrationStatus> = _calibration.asStateFlow()

    public fun updateCalibration(
        volumeFraction: Float,
        noiseFloor: AudioNoiseFloor,
        micPermissionGranted: Boolean,
    ) {
        _calibration.value =
            AudioCalibrationStatus(
                isExperimental = true,
                volumeFraction = volumeFraction.coerceIn(0f, 1f),
                noiseFloor = noiseFloor,
                micPermissionGranted = micPermissionGranted,
            )
    }

    public suspend fun sendTinyPayload(payload: ByteArray): AudioSendResult {
        val status = _calibration.value
        return when {
            payload.isEmpty() -> AudioSendResult.Rejected("Audio payload must not be empty")
            payload.size > MAX_TINY_PAYLOAD_BYTES ->
                AudioSendResult.Rejected("Payload ${payload.size}B exceeds ultrasonic cap ($MAX_TINY_PAYLOAD_BYTES B)")
            !status.isVolumeAdequate ->
                AudioSendResult.Rejected("Speaker volume too low for ultrasonic hop (increase to >= 50%)")
            status.noiseFloor == AudioNoiseFloor.TOO_NOISY ->
                AudioSendResult.Rejected("Environment too noisy for experimental ultrasonic hop")
            else -> transmitWithRetries(payload.copyOf())
        }
    }

    private suspend fun transmitWithRetries(payload: ByteArray): AudioSendResult {
        var succeededAttempt = 0
        for (attempt in 1..maxRetries) {
            if (modemBridge.emitTonePayload(payload)) {
                succeededAttempt = attempt
                break
            }
        }
        return if (succeededAttempt > 0) {
            AudioSendResult.Transmitted(attemptsUsed = succeededAttempt)
        } else {
            AudioSendResult.Rejected("Ultrasonic tone transmit failed after $maxRetries attempts")
        }
    }

    public companion object {
        public const val TRANSPORT_ID: String = "audio-ultrasonic"
        public const val TARGET_BENCHMARK_BYTES: Int = 50
        public const val MAX_TINY_PAYLOAD_BYTES: Int = 64
        public const val DEFAULT_MAX_RETRIES: Int = 3
    }
}
