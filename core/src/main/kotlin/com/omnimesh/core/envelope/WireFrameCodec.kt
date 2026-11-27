package com.omnimesh.core.envelope

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.store.Bytes
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Exact Phase 1 protocol constants matching `docs/protocol-spec.md`.
 */
public object ProtocolConstants {
    public const val PROTOCOL_VERSION: Int = 0x01
    public const val V1_HEADER_LEN: Int = 32
    public const val MAX_FORWARD_COMPAT_HEADER_LEN: Int = 64

    public const val MSG_TYPE_DIRECT_MESSAGE: Int = 0x01
    public const val MSG_TYPE_DELIVERY_RECEIPT: Int = 0x02
    public const val MSG_TYPE_PUBLIC_SIGNED: Int = 0x80

    public const val FLAG_FORWARD_COMPAT: Int = 0x01
    public const val FLAG_URGENT: Int = 0x02
    public const val IMMUTABLE_FLAGS_MASK: Int = 0x7F

    public const val DEFAULT_TTL: Int = 7
    public const val MAX_HEADER_TTL: Int = 15
    public const val MAX_RELAYED_TTL: Int = 6

    public const val CODEC_NONE: Int = 0x00
    public const val CODEC_LZ4_BLOCK: Int = 0x01
    public const val CODEC_ZSTD_RESERVED: Int = 0x02

    public val PADDING_BUCKETS: IntArray = intArrayOf(320, 512, 1024, 2048, 4096)
    public const val ENC_BLOB_OVERHEAD: Int = 56
    public val VALID_BLOB_LENS: Set<Int> = PADDING_BUCKETS.map { it + ENC_BLOB_OVERHEAD }.toSet()
    public const val MAX_FORWARD_COMPAT_BLOB_LEN: Int = 4608

    public const val MAX_CHAT_TEXT_BYTES: Int = 3584
    public const val MAX_UNCOMPRESSED_BYTES: Int = 4091
    public const val MAX_LZ4_RATIO: Int = 16
    public const val CANONICAL_FRAG_PAYLOAD_BYTES: Int = 448
    public const val MAX_V1_FRAME_BYTES: Int = V1_HEADER_LEN + CANONICAL_FRAG_PAYLOAD_BYTES
    public const val MAX_FRAG_TOTAL: Int = 32

    public const val DEFAULT_EXPIRY_MS: Long = 86_400_000L
    public const val PHASE1_MAX_RELAY_RETENTION_SEC: Long = 86_400L
    public const val SNEAKERNET_MAX_RETENTION_SEC: Long = 604_800L
    public const val CLOCK_SKEW_GRACE_MS: Long = 300_000L
    public const val CLOCK_SKEW_GRACE_SEC: Long = 300L
    public const val RELAY_EXPIRY_QUANTUM_SEC: Long = 3_600L
    public const val RELAY_EXPIRY_QUANTUM_MS: Long = 3_600_000L

    public const val MAX_INCOMPLETE_PER_NEIGHBOR: Int = 8
    public const val MAX_TOTAL_INCOMPLETE: Int = 64
    public const val REASSEMBLY_TIMEOUT_MS: Long = 600_000L
    public const val SEEN_CACHE_MAX_ENTRIES: Int = 10_000
    public const val MAX_RELAY_QUEUE_FRAMES: Int = 512
    public const val RECEIPT_WAIT_UNCONFIRMED_MS: Long = 60_000L

    public const val CANONICAL_SIGNED_LEN: Int = 194
    public const val AEAD_AAD_LEN: Int = 81
}

public enum class ProtocolError {
    MALFORMED_FRAME,
    UNSUPPORTED_VERSION,
    INVALID_PAYLOAD_LEN,
    INVALID_HEADER_FLAGS,
    UNSUPPORTED_MSG_TYPE,
    INVALID_TTL,
    INVALID_FRAGMENT_BOUNDS,
    INVALID_ENCRYPTED_LEN,
    SINGLE_FRAG_LEN_MISMATCH,
    EXPIRED,
    CONFLICTING_FRAGMENT,
    INCOMPLETE_FRAGMENTS,
    REASSEMBLY_LEN_MISMATCH,
    INVALID_EPHEMERAL_KEY,
    NOT_FOR_RECIPIENT,
    AEAD_AUTH_FAILED,
    INVALID_PADDING_BUCKET,
    INVALID_CONTAINER_LEN,
    INVALID_UNCOMPRESSED_LEN,
    NONZERO_PADDING,
    RAW_LENGTH_MISMATCH,
    LZ4_NOT_SMALLER,
    LZ4_RATIO_EXCEEDED,
    UNSUPPORTED_CODEC,
    LZ4_DECOMPRESS_FAILED,
    INNER_OUTER_MISMATCH,
    RECIPIENT_MISMATCH,
    SENDER_KEY_ID_MISMATCH,
    INVALID_TIMESTAMPS,
    FUTURE_MESSAGE,
    RELAY_EXPIRY_MISMATCH,
    BODY_TYPE_MISMATCH,
    INVALID_SIGNATURE,
    PAYLOAD_TOO_LARGE,
}

public class ProtocolException(
    public val error: ProtocolError,
    message: String = error.name,
    cause: Throwable? = null,
) : Exception(message, cause)

internal fun requireProto(
    condition: Boolean,
    error: ProtocolError,
    message: String = error.name,
) {
    if (!condition) {
        throw ProtocolException(error, message)
    }
}

public data class WireHeader(
    val version: Int,
    val headerLen: Int,
    val msgType: Int,
    val flags: Int,
    val ttl: Int,
    val fragIndex: Int,
    val fragTotal: Int,
    val reserved: Int,
    val msgId: Bytes,
    val relayExpirySec: Long,
) {
    public val immutableFlags: Int
        get() = flags and ProtocolConstants.IMMUTABLE_FLAGS_MASK
}

public data class ParsedWireFrame(
    val header: WireHeader,
    val payloadLen: Int,
    val totalEncryptedLen: Int,
    val headerExt: Bytes,
    val fragPayload: Bytes,
    val forwardCompatRelayOnly: Boolean,
    val rawBytes: Bytes,
)

/**
 * Binary 32-byte wire header codec, forward-compatibility validator, and canonical fragmenter.
 */
public object WireFrameCodec {
    public fun encode(
        header: WireHeader,
        totalEncryptedLen: Int,
        fragPayload: ByteArray,
        headerExt: ByteArray = ByteArray(0),
    ): ByteArray {
        require(header.msgId.size == 16) { "msgId must be 16 bytes" }
        require(header.headerLen == ProtocolConstants.V1_HEADER_LEN + headerExt.size) {
            "headerLen must equal 32 + headerExt.size"
        }
        val buf =
            ByteBuffer
                .allocate(header.headerLen + fragPayload.size)
                .order(ByteOrder.BIG_ENDIAN)
        buf.put(header.version.toByte())
        buf.put(header.headerLen.toByte())
        buf.put(header.msgType.toByte())
        buf.put(header.flags.toByte())
        buf.put(header.ttl.toByte())
        buf.put(header.fragIndex.toByte())
        buf.put(header.fragTotal.toByte())
        buf.put(header.reserved.toByte())
        buf.put(header.msgId.toByteArray())
        buf.putInt(header.relayExpirySec.toInt())
        buf.putShort(fragPayload.size.toShort())
        buf.putShort(totalEncryptedLen.toShort())
        if (headerExt.isNotEmpty()) {
            buf.put(headerExt)
        }
        buf.put(fragPayload)
        return buf.array()
    }

    public fun parseAndValidate(
        frame: ByteArray,
        nowWallSec: Long,
        maxFragPayloadBytes: Int = ProtocolConstants.CANONICAL_FRAG_PAYLOAD_BYTES,
    ): ParsedWireFrame {
        if (frame.size < ProtocolConstants.V1_HEADER_LEN) {
            throw ProtocolException(ProtocolError.MALFORMED_FRAME)
        }
        val buf = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get().toInt() and 0xFF
        val headerLen = buf.get().toInt() and 0xFF
        val msgType = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val ttl = buf.get().toInt() and 0xFF
        val fragIndex = buf.get().toInt() and 0xFF
        val fragTotal = buf.get().toInt() and 0xFF
        val reserved = buf.get().toInt() and 0xFF
        val msgIdBytes = ByteArray(16)
        buf.get(msgIdBytes)
        val relayExpirySec = buf.getInt().toLong() and 0xFFFFFFFFL
        val payloadLen = buf.getShort().toInt() and 0xFFFF
        val totalEncryptedLen = buf.getShort().toInt() and 0xFFFF

        if (version == 0) {
            throw ProtocolException(ProtocolError.UNSUPPORTED_VERSION)
        }

        val header =
            WireHeader(
                version = version,
                headerLen = headerLen,
                msgType = msgType,
                flags = flags,
                ttl = ttl,
                fragIndex = fragIndex,
                fragTotal = fragTotal,
                reserved = reserved,
                msgId = Bytes.copyOf(msgIdBytes),
                relayExpirySec = relayExpirySec,
            )

        if (version > ProtocolConstants.PROTOCOL_VERSION) {
            return validateForwardCompat(frame, header, payloadLen, totalEncryptedLen, nowWallSec, maxFragPayloadBytes)
        }

        validateV1(frame, header, payloadLen, totalEncryptedLen, nowWallSec, maxFragPayloadBytes)
        return ParsedWireFrame(
            header = header,
            payloadLen = payloadLen,
            totalEncryptedLen = totalEncryptedLen,
            headerExt = Bytes.copyOf(ByteArray(0)),
            fragPayload = Bytes.copyOf(frame.copyOfRange(headerLen, frame.size)),
            forwardCompatRelayOnly = false,
            rawBytes = Bytes.copyOf(frame),
        )
    }

    private fun validateForwardCompat(
        frame: ByteArray,
        header: WireHeader,
        payloadLen: Int,
        totalEncryptedLen: Int,
        nowWallSec: Long,
        maxFragPayloadBytes: Int,
    ): ParsedWireFrame {
        val compatOk =
            (header.flags and ProtocolConstants.FLAG_FORWARD_COMPAT) == ProtocolConstants.FLAG_FORWARD_COMPAT &&
                header.headerLen in ProtocolConstants.V1_HEADER_LEN..ProtocolConstants.MAX_FORWARD_COMPAT_HEADER_LEN &&
                frame.size == header.headerLen + payloadLen &&
                payloadLen in 1..maxFragPayloadBytes &&
                totalEncryptedLen in 1..ProtocolConstants.MAX_FORWARD_COMPAT_BLOB_LEN &&
                header.fragTotal in 1..ProtocolConstants.MAX_FRAG_TOTAL &&
                header.fragIndex < header.fragTotal &&
                header.ttl <= ProtocolConstants.MAX_HEADER_TTL &&
                header.msgType != 0x00 &&
                header.msgType != ProtocolConstants.MSG_TYPE_PUBLIC_SIGNED
        if (!compatOk) {
            throw ProtocolException(ProtocolError.UNSUPPORTED_VERSION)
        }
        if (header.relayExpirySec + ProtocolConstants.CLOCK_SKEW_GRACE_SEC < nowWallSec) {
            throw ProtocolException(ProtocolError.EXPIRED)
        }
        return ParsedWireFrame(
            header = header,
            payloadLen = payloadLen,
            totalEncryptedLen = totalEncryptedLen,
            headerExt = Bytes.copyOf(frame.copyOfRange(ProtocolConstants.V1_HEADER_LEN, header.headerLen)),
            fragPayload = Bytes.copyOf(frame.copyOfRange(header.headerLen, frame.size)),
            forwardCompatRelayOnly = true,
            rawBytes = Bytes.copyOf(frame),
        )
    }

    private fun validateV1(
        frame: ByteArray,
        header: WireHeader,
        payloadLen: Int,
        totalEncryptedLen: Int,
        nowWallSec: Long,
        maxFragPayloadBytes: Int,
    ) {
        requireProto(header.headerLen == ProtocolConstants.V1_HEADER_LEN, ProtocolError.MALFORMED_FRAME)
        requireProto(frame.size == header.headerLen + payloadLen, ProtocolError.MALFORMED_FRAME)
        requireProto(payloadLen in 1..maxFragPayloadBytes, ProtocolError.INVALID_PAYLOAD_LEN)
        requireProto(header.reserved == 0, ProtocolError.INVALID_HEADER_FLAGS)
        requireProto((header.flags and 0xFE) == 0, ProtocolError.INVALID_HEADER_FLAGS)
        val supportedType =
            header.msgType == ProtocolConstants.MSG_TYPE_DIRECT_MESSAGE ||
                header.msgType == ProtocolConstants.MSG_TYPE_DELIVERY_RECEIPT
        requireProto(supportedType, ProtocolError.UNSUPPORTED_MSG_TYPE)
        requireProto(header.ttl <= ProtocolConstants.MAX_HEADER_TTL, ProtocolError.INVALID_TTL)
        requireProto(header.fragTotal in 1..ProtocolConstants.MAX_FRAG_TOTAL, ProtocolError.INVALID_FRAGMENT_BOUNDS)
        requireProto(header.fragIndex < header.fragTotal, ProtocolError.INVALID_FRAGMENT_BOUNDS)
        requireProto(totalEncryptedLen in ProtocolConstants.VALID_BLOB_LENS, ProtocolError.INVALID_ENCRYPTED_LEN)
        requireProto(
            header.fragTotal != 1 || payloadLen == totalEncryptedLen,
            ProtocolError.SINGLE_FRAG_LEN_MISMATCH,
        )
        requireProto(
            header.relayExpirySec + ProtocolConstants.CLOCK_SKEW_GRACE_SEC >= nowWallSec,
            ProtocolError.EXPIRED,
        )
    }

    /**
     * Returns a copy of [frame] with `ttl` decremented for relay (`min(ttl - 1, 6)`),
     * or `null` if `ttl < 2` (local delivery only, never relay).
     */
    public fun decrementTtlForRelay(
        frame: ByteArray,
        maxRelayedTtl: Int = ProtocolConstants.MAX_RELAYED_TTL,
    ): ByteArray? {
        val incomingTtl = if (frame.size >= ProtocolConstants.V1_HEADER_LEN) frame[4].toInt() and 0xFF else 0
        val nextTtl = if (incomingTtl >= 2) minOf(incomingTtl - 1, maxRelayedTtl) else 0
        return if (nextTtl >= 1) {
            frame.copyOf().also { it[4] = nextTtl.toByte() }
        } else {
            null
        }
    }

    /**
     * 16-byte SHA-256 prefix over all immutable frame bytes (excluding `ttl` and mutable flag bit 7).
     */
    public fun computeDedupeContentDigest(
        crypto: CryptoBackend,
        frame: ByteArray,
    ): Bytes {
        require(frame.size >= ProtocolConstants.V1_HEADER_LEN) { "Frame shorter than v1 header" }
        val headerLen = frame[1].toInt() and 0xFF
        val payloadLen = ((frame[28].toInt() and 0xFF) shl 8) or (frame[29].toInt() and 0xFF)
        require(frame.size >= headerLen + payloadLen) { "Truncated frame" }

        val buf = ByteBuffer.allocate(31 + (headerLen - 32) + payloadLen).order(ByteOrder.BIG_ENDIAN)
        buf.put(frame[0]) // version
        buf.put(frame[1]) // header_len
        buf.put(frame[2]) // msg_type
        buf.put((frame[3].toInt() and ProtocolConstants.IMMUTABLE_FLAGS_MASK).toByte()) // immutable flags
        // skip frame[4] (ttl)
        buf.put(frame[5]) // frag_index
        buf.put(frame[6]) // frag_total
        buf.put(frame[7]) // reserved
        buf.put(frame, 8, 24) // msg_id (16B) + relay_expiry_sec (4B) + payload_len (2B) + total_encrypted_len (2B)
        if (headerLen > 32) {
            buf.put(frame, 32, headerLen - 32)
        }
        buf.put(frame, headerLen, payloadLen)
        return Bytes.copyOf(crypto.sha256(buf.array()).copyOfRange(0, 16))
    }

    public fun fragmentEncryptedBlob(
        msgId: Bytes,
        msgType: Int,
        relayExpirySec: Long,
        encryptedBlob: ByteArray,
        ttl: Int = ProtocolConstants.DEFAULT_TTL,
        flags: Int = 0,
        fragPayloadSize: Int = ProtocolConstants.CANONICAL_FRAG_PAYLOAD_BYTES,
    ): List<ByteArray> {
        require(fragPayloadSize >= 1) { "fragPayloadSize must be >= 1" }
        val totalLen = encryptedBlob.size
        val fragTotal = (totalLen + fragPayloadSize - 1) / fragPayloadSize
        require(fragTotal in 1..ProtocolConstants.MAX_FRAG_TOTAL) {
            "Fragment count $fragTotal exceeds limit ${ProtocolConstants.MAX_FRAG_TOTAL}"
        }
        return (0 until fragTotal).map { idx ->
            val start = idx * fragPayloadSize
            val end = minOf(start + fragPayloadSize, totalLen)
            val chunk = encryptedBlob.copyOfRange(start, end)
            val header =
                WireHeader(
                    version = ProtocolConstants.PROTOCOL_VERSION,
                    headerLen = ProtocolConstants.V1_HEADER_LEN,
                    msgType = msgType,
                    flags = flags,
                    ttl = ttl,
                    fragIndex = idx,
                    fragTotal = fragTotal,
                    reserved = 0,
                    msgId = msgId,
                    relayExpirySec = relayExpirySec,
                )
            encode(header = header, totalEncryptedLen = totalLen, fragPayload = chunk)
        }
    }
}
