package com.omnimesh.transport.radio

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.publicmode.AmateurRadioPublicCodec
import com.omnimesh.core.publicmode.PublicSignedRadioMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Explicit frame payload classification enforced at the Phase 6 public amateur-radio boundary.
 */
public data class PublicRadioFrame(
    val msgTypeByte: Int,
    val isEncryptedPayload: Boolean,
    val callsign: String,
    val signedPlaintextBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PublicRadioFrame) return false
        return msgTypeByte == other.msgTypeByte &&
            isEncryptedPayload == other.isEncryptedPayload &&
            callsign == other.callsign &&
            signedPlaintextBytes.contentEquals(other.signedPlaintextBytes)
    }

    override fun hashCode(): Int {
        var result = msgTypeByte
        result = 31 * result + isEncryptedPayload.hashCode()
        result = 31 * result + callsign.hashCode()
        result = 31 * result + signedPlaintextBytes.contentHashCode()
        return result
    }
}

public data class PublicRadioModeState(
    val isActive: Boolean = false,
    val receiveOnly: Boolean = true,
    val licensedCallsign: String = "",
    val transmitAuthorized: Boolean = false,
    val bannerText: String = AMBER_BANNER_TEXT,
) {
    public val canTransmit: Boolean
        get() = isActive && !receiveOnly && transmitAuthorized && isValidCallsign(licensedCallsign)

    public companion object {
        public const val AMBER_BANNER_TEXT: String = "PUBLIC, not encrypted"

        public fun isValidCallsign(callsign: String): Boolean {
            val cleaned = callsign.trim().uppercase()
            return cleaned.length in 3..10 && cleaned.all { it in 'A'..'Z' || it in '0'..'9' || it == '/' }
        }
    }
}

public sealed interface RadioTransmitResult {
    public data object TransmittedPublicSigned : RadioTransmitResult

    public data class Rejected(
        val reason: String,
    ) : RadioTransmitResult
}

public interface AcousticRadioModem {
    public suspend fun modulatePublicFrame(bytes: ByteArray): Boolean
}

/**
 * Phase 6 Receive-First Amateur/Shortwave Acoustic Radio Adapter (`OmniMesh-Project-Doc.md` §9 & Phase 6).
 *
 * Security & regulatory invariants enforced here:
 * 1. Receive-only by default (`receiveOnly = true`).
 * 2. Transmitting requires a valid amateur-radio callsign + explicit authorization confirmation.
 * 3. **Encrypted payloads are strictly rejected** (`msgTypeByte != PUBLIC_SIGNED_MSG_TYPE` or
 *    `isEncryptedPayload == true`), keeping signed-only public radio strictly separate from private chat.
 */
public class RadioPublicAudioAdapter(
    private val modem: AcousticRadioModem,
) {
    private val _state = MutableStateFlow(PublicRadioModeState())
    public val state: StateFlow<PublicRadioModeState> = _state.asStateFlow()

    public fun startReceiveOnly() {
        _state.value = _state.value.copy(isActive = true, receiveOnly = true, transmitAuthorized = false)
    }

    public fun stop() {
        _state.value = _state.value.copy(isActive = false, receiveOnly = true, transmitAuthorized = false)
    }

    public fun enableLicensedTransmit(
        callsign: String,
        confirmedAmateurLicence: Boolean,
    ): Boolean {
        val cleaned = callsign.trim().uppercase()
        val allowed = confirmedAmateurLicence && PublicRadioModeState.isValidCallsign(cleaned)
        if (allowed) {
            _state.value =
                _state.value.copy(
                    isActive = true,
                    receiveOnly = false,
                    licensedCallsign = cleaned,
                    transmitAuthorized = true,
                )
        }
        return allowed
    }

    public suspend fun transmitPublicSigned(frame: PublicRadioFrame): RadioTransmitResult {
        val current = _state.value
        val looksEncryptedV1 = isEncryptedOmniMeshV1Envelope(frame.signedPlaintextBytes)
        return when {
            frame.isEncryptedPayload || frame.msgTypeByte != PUBLIC_SIGNED_MSG_TYPE || looksEncryptedV1 ->
                RadioTransmitResult.Rejected("Encrypted payloads are forbidden in public amateur-radio mode")
            !current.canTransmit ->
                RadioTransmitResult.Rejected("Radio adapter is in receive-only mode or missing licensed callsign")
            frame.signedPlaintextBytes.isEmpty() || frame.signedPlaintextBytes.size > MAX_PUBLIC_FRAME_BYTES ->
                RadioTransmitResult.Rejected("Public radio frame must be 1..$MAX_PUBLIC_FRAME_BYTES bytes")
            modem.modulatePublicFrame(frame.signedPlaintextBytes.copyOf()) ->
                RadioTransmitResult.TransmittedPublicSigned
            else -> RadioTransmitResult.Rejected("Acoustic modem failed to transmit")
        }
    }

    /**
     * Verifies and decodes an inbound raw Phase 6 public radio frame using Person A's
     * [AmateurRadioPublicCodec], strictly rejecting any encrypted OmniMesh frame (`msg_type != 0x80`).
     */
    public fun decodeAndVerifyInbound(
        crypto: CryptoBackend,
        rawFrame: ByteArray,
    ): Result<PublicSignedRadioMessage> = runCatching { AmateurRadioPublicCodec.decodeAndVerify(crypto, rawFrame) }

    private fun isEncryptedOmniMeshV1Envelope(raw: ByteArray): Boolean {
        val headerLen = if (raw.size >= 3) raw[1].toInt() and 0xFF else -1
        val msgType = if (raw.size >= 3) raw[2].toInt() and 0xFF else -1
        val isEncryptedType =
            msgType == ProtocolConstants.MSG_TYPE_DIRECT_MESSAGE ||
                msgType == ProtocolConstants.MSG_TYPE_DELIVERY_RECEIPT
        return headerLen == ProtocolConstants.V1_HEADER_LEN && isEncryptedType
    }

    public companion object {
        public const val TRANSPORT_ID: String = "radio-audio"

        /** Reserved Phase 6 wire `msg_type` in `docs/protocol-spec.md` §3.1 (`0x80`). */
        public const val PUBLIC_SIGNED_MSG_TYPE: Int = 0x80
        public const val MAX_PUBLIC_FRAME_BYTES: Int = 340
    }
}
