package com.omnimesh.core.envelope

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.store.Bytes
import java.io.ByteArrayOutputStream
import java.util.Base64

public data class TextChatData(
    val text: String,
    val replyToMsgIdHex: String = "",
)

public data class DeliveryReceiptData(
    val ackedMsgId: Bytes,
    val receivedAtMs: Long,
)

public data class InnerMessageData(
    val protocolVersion: Int,
    val msgId: Bytes,
    val senderEd25519Pk: Bytes,
    val senderX25519Pk: Bytes,
    val senderKeyId: Bytes,
    val recipientEd25519Pk: Bytes,
    val recipientKeyId: Bytes,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val signature: Bytes,
    val chat: TextChatData? = null,
    val receipt: DeliveryReceiptData? = null,
)

public data class ContactCardData(
    val cardVersion: Int = 1,
    val displayName: String,
    val ed25519Pk: Bytes,
    val x25519Pk: Bytes,
    val keyId: Bytes,
)

/**
 * Canonical tag-ordered Protobuf v3 codec matching `docs/proto/omnimesh.proto`.
 */
public object ProtoCodec {
    private const val WIRE_VARINT = 0
    private const val WIRE_LENGTH_DELIMITED = 2

    public fun encodeInnerMessage(msg: InnerMessageData): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarintField(out, 1, msg.protocolVersion.toLong())
        writeBytesField(out, 2, msg.msgId.toByteArray())
        writeBytesField(out, 3, msg.senderEd25519Pk.toByteArray())
        writeBytesField(out, 4, msg.senderKeyId.toByteArray())
        writeBytesField(out, 5, msg.recipientEd25519Pk.toByteArray())
        writeBytesField(out, 6, msg.recipientKeyId.toByteArray())
        writeVarintField(out, 7, msg.createdAtMs)
        writeVarintField(out, 8, msg.expiresAtMs)
        writeBytesField(out, 9, msg.signature.toByteArray())
        msg.chat?.let { writeBytesField(out, 10, encodeTextChatBody(it)) }
        msg.receipt?.let { writeBytesField(out, 11, encodeDeliveryReceiptBody(it)) }
        writeBytesField(out, 12, msg.senderX25519Pk.toByteArray())
        return out.toByteArray()
    }

    public fun decodeInnerMessage(bytes: ByteArray): InnerMessageData {
        val fields = parseFields(bytes)
        return InnerMessageData(
            protocolVersion = fields.varint(1)?.toInt() ?: 0,
            msgId = Bytes.copyOf(fields.bytes(2) ?: ByteArray(0)),
            senderEd25519Pk = Bytes.copyOf(fields.bytes(3) ?: ByteArray(0)),
            senderKeyId = Bytes.copyOf(fields.bytes(4) ?: ByteArray(0)),
            recipientEd25519Pk = Bytes.copyOf(fields.bytes(5) ?: ByteArray(0)),
            recipientKeyId = Bytes.copyOf(fields.bytes(6) ?: ByteArray(0)),
            createdAtMs = fields.varint(7) ?: 0L,
            expiresAtMs = fields.varint(8) ?: 0L,
            signature = Bytes.copyOf(fields.bytes(9) ?: ByteArray(0)),
            chat = fields.bytes(10)?.let { decodeTextChatBody(it) },
            receipt = fields.bytes(11)?.let { decodeDeliveryReceiptBody(it) },
            senderX25519Pk = Bytes.copyOf(fields.bytes(12) ?: ByteArray(0)),
        )
    }

    public fun encodeTextChatBody(body: TextChatData): ByteArray {
        val out = ByteArrayOutputStream()
        writeBytesField(out, 1, body.text.toByteArray(Charsets.UTF_8))
        if (body.replyToMsgIdHex.isNotEmpty()) {
            writeBytesField(out, 2, body.replyToMsgIdHex.toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    public fun decodeTextChatBody(bytes: ByteArray): TextChatData {
        val fields = parseFields(bytes)
        val text = fields.bytes(1)?.toString(Charsets.UTF_8) ?: ""
        val reply = fields.bytes(2)?.toString(Charsets.UTF_8) ?: ""
        return TextChatData(text = text, replyToMsgIdHex = reply)
    }

    public fun encodeDeliveryReceiptBody(body: DeliveryReceiptData): ByteArray {
        val out = ByteArrayOutputStream()
        writeBytesField(out, 1, body.ackedMsgId.toByteArray())
        writeVarintField(out, 2, body.receivedAtMs)
        return out.toByteArray()
    }

    public fun decodeDeliveryReceiptBody(bytes: ByteArray): DeliveryReceiptData {
        val fields = parseFields(bytes)
        return DeliveryReceiptData(
            ackedMsgId = Bytes.copyOf(fields.bytes(1) ?: ByteArray(0)),
            receivedAtMs = fields.varint(2) ?: 0L,
        )
    }

    public fun encodeContactCard(card: ContactCardData): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarintField(out, 1, card.cardVersion.toLong())
        writeBytesField(out, 2, card.displayName.toByteArray(Charsets.UTF_8))
        writeBytesField(out, 3, card.ed25519Pk.toByteArray())
        writeBytesField(out, 4, card.x25519Pk.toByteArray())
        writeBytesField(out, 5, card.keyId.toByteArray())
        return out.toByteArray()
    }

    public fun decodeContactCard(bytes: ByteArray): ContactCardData {
        val fields = parseFields(bytes)
        return ContactCardData(
            cardVersion = fields.varint(1)?.toInt() ?: 0,
            displayName = fields.bytes(2)?.toString(Charsets.UTF_8) ?: "",
            ed25519Pk = Bytes.copyOf(fields.bytes(3) ?: ByteArray(0)),
            x25519Pk = Bytes.copyOf(fields.bytes(4) ?: ByteArray(0)),
            keyId = Bytes.copyOf(fields.bytes(5) ?: ByteArray(0)),
        )
    }

    private fun writeVarint(
        out: ByteArrayOutputStream,
        value: Long,
    ) {
        var v = value
        while (true) {
            val low = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(low)
                return
            }
            out.write(low or 0x80)
        }
    }

    private fun writeVarintField(
        out: ByteArrayOutputStream,
        fieldNum: Int,
        value: Long,
    ) {
        if (value == 0L) return
        writeVarint(out, ((fieldNum shl 3) or WIRE_VARINT).toLong())
        writeVarint(out, value)
    }

    private fun writeBytesField(
        out: ByteArrayOutputStream,
        fieldNum: Int,
        data: ByteArray,
    ) {
        if (data.isEmpty()) return
        writeVarint(out, ((fieldNum shl 3) or WIRE_LENGTH_DELIMITED).toLong())
        writeVarint(out, data.size.toLong())
        out.write(data)
    }

    private class ParsedFields(
        private val varints: Map<Int, Long>,
        private val chunks: Map<Int, ByteArray>,
    ) {
        fun varint(fieldNum: Int): Long? = varints[fieldNum]

        fun bytes(fieldNum: Int): ByteArray? = chunks[fieldNum]
    }

    private fun parseFields(buf: ByteArray): ParsedFields {
        val varints = mutableMapOf<Int, Long>()
        val chunks = mutableMapOf<Int, ByteArray>()
        var pos = 0
        while (pos < buf.size) {
            val (tag, nextPos) = readVarint(buf, pos)
            pos = nextPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                WIRE_VARINT -> {
                    val (v, afterVal) = readVarint(buf, pos)
                    varints[fieldNum] = v
                    pos = afterVal
                }

                WIRE_LENGTH_DELIMITED -> {
                    val (lenLong, afterLen) = readVarint(buf, pos)
                    val len = lenLong.toInt()
                    if (len < 0 || afterLen + len > buf.size) {
                        throw ProtocolException(ProtocolError.MALFORMED_FRAME, "Truncated protobuf field")
                    }
                    chunks[fieldNum] = buf.copyOfRange(afterLen, afterLen + len)
                    pos = afterLen + len
                }

                else -> throw ProtocolException(ProtocolError.MALFORMED_FRAME, "Unsupported wire type $wireType")
            }
        }
        return ParsedFields(varints, chunks)
    }

    private fun readVarint(
        buf: ByteArray,
        start: Int,
    ): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (true) {
            if (pos >= buf.size) {
                throw ProtocolException(ProtocolError.MALFORMED_FRAME, "Truncated protobuf varint")
            }
            val b = buf[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return result to pos
            }
            shift += 7
            if (shift >= 64) {
                throw ProtocolException(ProtocolError.MALFORMED_FRAME, "Protobuf varint overflow")
            }
        }
    }
}

/**
 * Phase 1 static QR / copy-paste Contact Card URI encoder & validator (`omnimesh://c/v1/<base64url>`).
 */
public object ContactCardUriCodec {
    public const val URI_PREFIX: String = "omnimesh://c/v1/"
    private const val MAX_DISPLAY_NAME_BYTES = 64

    public fun encodeUri(card: ContactCardData): String {
        val raw = ProtoCodec.encodeContactCard(card)
        return URI_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    public fun decodeAndValidateUri(
        crypto: CryptoBackend,
        uri: String,
    ): ContactCardData {
        val trimmed = uri.trim()
        require(trimmed.startsWith(URI_PREFIX)) { "Contact card URI must start with $URI_PREFIX" }
        val encoded = trimmed.removePrefix(URI_PREFIX)
        val raw = Base64.getUrlDecoder().decode(encoded)
        val card = ProtoCodec.decodeContactCard(raw)
        validateCard(crypto, card)
        return card
    }

    public fun validateCard(
        crypto: CryptoBackend,
        card: ContactCardData,
    ) {
        require(card.cardVersion == 1) { "Unsupported contact card version: ${card.cardVersion}" }
        val nameBytes = card.displayName.trim().toByteArray(Charsets.UTF_8)
        require(nameBytes.size in 1..MAX_DISPLAY_NAME_BYTES) { "Display name must be 1..64 UTF-8 bytes" }
        require(card.ed25519Pk.size == 32 && card.x25519Pk.size == 32 && card.keyId.size == 8) {
            "Invalid key lengths in contact card"
        }
        require(!ProtocolCrypto.isAllZero(card.x25519Pk.toByteArray())) {
            "Contact X25519 public key must not be all-zero"
        }
        val expectedKeyId =
            ProtocolCrypto.deriveKeyId(
                crypto,
                card.ed25519Pk.toByteArray(),
                card.x25519Pk.toByteArray(),
            )
        require(card.keyId == expectedKeyId) { "Contact card key_id does not match public keys" }
    }
}
