package com.omnimesh.core.publicmode

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.store.Bytes
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Thrown whenever an encrypted OmniMesh payload (`DIRECT_MESSAGE` / `DELIVERY_RECEIPT` or non-public type)
 * is submitted to the Phase 6 Amateur Radio Signed-Only Public Mode adapter.
 *
 * Regulatory invariant (`docs/OmniMesh-Project-Doc.md` §9 & §10 Phase 6):
 * Encrypting traffic on amateur radio bands is generally prohibited; public mode allows ONLY
 * plaintext messages authenticated with Ed25519 signatures and strictly rejects encrypted payloads.
 */
public class EncryptedPayloadForbiddenInPublicModeException(
    message: String = "Encrypted payloads are strictly forbidden in amateur-radio public mode",
) : SecurityException(message)

public data class PublicSignedRadioMessage(
    val msgId: Bytes,
    val callsign: String,
    val createdAtMs: Long,
    val senderEd25519Pk: Bytes,
    val plaintext: String,
    val signature: Bytes,
)

/**
 * Phase 6 Receive-First Signed-Only Public Amateur-Radio Message Codec (`msg_type = 0x80`).
 */
public object AmateurRadioPublicCodec {
    public const val PUBLIC_VERSION: Int = 0x01
    public const val PUBLIC_MSG_TYPE: Int = ProtocolConstants.MSG_TYPE_PUBLIC_SIGNED // 0x80
    public const val MAX_PUBLIC_TEXT_BYTES: Int = 200
    private val SIGN_DOMAIN = "omnimesh.v1.public.radio".toByteArray(Charsets.US_ASCII)
    private val CALLSIGN_REGEX = Regex("^[A-Z0-9]{3,10}(-[0-9]{1,2})?$")

    public fun isValidAmateurCallsign(callsign: String): Boolean = CALLSIGN_REGEX.matches(callsign.trim().uppercase())

    public suspend fun createAndSign(
        crypto: CryptoBackend,
        keyStore: KeyStore,
        callsign: String,
        plaintext: String,
        createdAtMs: Long,
        msgIdOverride: Bytes? = null,
    ): ByteArray {
        val normalizedCallsign = callsign.trim().uppercase()
        require(isValidAmateurCallsign(normalizedCallsign)) {
            "Valid licensed amateur radio callsign is required to transmit in public mode: '$callsign'"
        }
        val textBytes = plaintext.toByteArray(Charsets.UTF_8)
        require(textBytes.size in 1..MAX_PUBLIC_TEXT_BYTES) {
            "Public radio plaintext must be 1..$MAX_PUBLIC_TEXT_BYTES UTF-8 bytes"
        }
        val callsignBytes = normalizedCallsign.toByteArray(Charsets.US_ASCII)
        val msgId = msgIdOverride ?: Bytes.copyOf(crypto.randomBytes(16))
        val identity = keyStore.getOrCreateIdentity()

        val unsigned =
            ByteBuffer
                .allocate(1 + 1 + 16 + 8 + 32 + 1 + callsignBytes.size + 2 + textBytes.size)
                .order(ByteOrder.BIG_ENDIAN)
                .put(PUBLIC_VERSION.toByte())
                .put(PUBLIC_MSG_TYPE.toByte())
                .put(msgId.toByteArray())
                .putLong(createdAtMs)
                .put(identity.ed25519PublicKey.toByteArray())
                .put(callsignBytes.size.toByte())
                .put(callsignBytes)
                .putShort(textBytes.size.toShort())
                .put(textBytes)
                .array()

        val sig = keyStore.signCanonicalBytes(Bytes.copyOf(SIGN_DOMAIN + unsigned)).toByteArray()
        return unsigned + sig
    }

    /**
     * Strictly verifies that [rawFrame] is a valid `PUBLIC_SIGNED (0x80)` plaintext frame and
     * REJECTS any encrypted OmniMesh frame (`msg_type = 0x01 / 0x02`, or any non-`0x80` type).
     */
    public fun decodeAndVerify(
        crypto: CryptoBackend,
        rawFrame: ByteArray,
    ): PublicSignedRadioMessage {
        rejectEncryptedFrame(rawFrame)
        require(rawFrame.size > 61 + 64) { "Truncated public radio message" }

        val unsignedLen = rawFrame.size - 64
        val unsigned = rawFrame.copyOfRange(0, unsignedLen)
        val signature = rawFrame.copyOfRange(unsignedLen, rawFrame.size)
        val buf = ByteBuffer.wrap(unsigned).order(ByteOrder.BIG_ENDIAN)

        val version = buf.get().toInt() and 0xFF
        val msgType = buf.get().toInt() and 0xFF
        require(version == PUBLIC_VERSION && msgType == PUBLIC_MSG_TYPE) { "Invalid public radio header" }

        val msgId = Bytes.copyOf(ByteArray(16).also { buf.get(it) })
        val createdAtMs = buf.getLong()
        val senderPk = ByteArray(32).also { buf.get(it) }
        val callsignLen = buf.get().toInt() and 0xFF
        require(callsignLen in 3..13 && buf.remaining() >= callsignLen + 2) { "Invalid callsign length" }
        val callsign = ByteArray(callsignLen).also { buf.get(it) }.toString(Charsets.US_ASCII)
        require(isValidAmateurCallsign(callsign)) { "Invalid callsign in public radio message" }
        val textLen = buf.getShort().toInt() and 0xFFFF
        require(textLen in 1..MAX_PUBLIC_TEXT_BYTES && buf.remaining() == textLen) { "Invalid public text length" }
        val text = ByteArray(textLen).also { buf.get(it) }.toString(Charsets.UTF_8)

        require(crypto.ed25519VerifyDetached(signature, SIGN_DOMAIN + unsigned, senderPk)) {
            "Invalid Ed25519 signature on public radio message"
        }

        return PublicSignedRadioMessage(
            msgId = msgId,
            callsign = callsign,
            createdAtMs = createdAtMs,
            senderEd25519Pk = Bytes.copyOf(senderPk),
            plaintext = text,
            signature = Bytes.copyOf(signature),
        )
    }

    /**
     * Policy gate invoked on BOTH transmit and receive paths of the Phase 6 amateur radio adapter.
     */
    public fun rejectEncryptedFrame(rawFrame: ByteArray) {
        val reason =
            when {
                rawFrame.size < 3 -> "Frame too short to be a valid public radio frame"
                else -> {
                    val byte1 = rawFrame[1].toInt() and 0xFF
                    val byte2 = rawFrame[2].toInt() and 0xFF
                    val isEncryptedV1 =
                        byte1 == ProtocolConstants.V1_HEADER_LEN &&
                            (
                                byte2 == ProtocolConstants.MSG_TYPE_DIRECT_MESSAGE ||
                                    byte2 == ProtocolConstants.MSG_TYPE_DELIVERY_RECEIPT
                            )
                    when {
                        isEncryptedV1 ->
                            "Refused encrypted OmniMesh envelope (msg_type=0x${byte2.toString(16)}) on public adapter"

                        byte1 != PUBLIC_MSG_TYPE ->
                            "Public radio accepts only PUBLIC_SIGNED (0x80); rejected 0x${byte1.toString(16)}"

                        else -> null
                    }
                }
            }
        if (reason != null) {
            throw EncryptedPayloadForbiddenInPublicModeException(reason)
        }
    }
}
