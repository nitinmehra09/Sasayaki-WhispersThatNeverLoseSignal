package com.omnimesh.core.nfc

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.envelope.ContactCardData
import com.omnimesh.core.envelope.ContactCardUriCodec
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Phase 2 Pure-Kotlin NFC Forum NDEF Contact Card Payload Codec (`docs/OmniMesh-Project-Doc.md` §10 Phase 2).
 *
 * Encodes a contact card as a single NDEF Well-Known Type URI (`TNF=0x01`, `Type="U"`,
 * URI prefix `0x00` = uncompressed URI) carrying the canonical `omnimesh://c/v1/<base64url>`
 * payload shared with static QR and copy-paste fallback.
 *
 * Constraints:
 * - Contact-only (public keys + display name + key ID; NEVER contains message payloads or private keys).
 * - Strictly bounded to `<= 1024` bytes (`< 1 KB`, fits on standard NTAG215/216 and NTAG213 tags).
 * - Pure Kotlin (`zero android.nfc.* imports`) so `:core` remains portable for Android & iOS.
 */
public object NfcContactPayloadCodec {
    public const val MAX_NFC_PAYLOAD_BYTES: Int = 1024

    // Single NDEF message record flags: MB=1 (0x80), ME=1 (0x40), CF=0, IL=0, TNF=0x01 (Well-Known)
    private const val HEADER_SHORT_URI: Byte = 0xD1.toByte() // SR=1 (1-byte payload length)
    private const val HEADER_LONG_URI: Byte = 0xC1.toByte() // SR=0 (4-byte payload length)
    private const val TYPE_LEN_URI: Byte = 0x01
    private const val TYPE_URI: Byte = 'U'.code.toByte()
    private const val URI_PREFIX_NONE: Byte = 0x00

    /**
     * Encodes a validated [ContactCardData] into a single-record NDEF message byte array (`<= 1024` bytes).
     */
    public fun encodeContactNdef(
        crypto: CryptoBackend,
        card: ContactCardData,
    ): ByteArray {
        ContactCardUriCodec.validateCard(crypto, card)
        val uriBytes = ContactCardUriCodec.encodeUri(card).toByteArray(Charsets.UTF_8)
        val payloadLen = 1 + uriBytes.size // 1 byte URI identifier code + URI UTF-8 bytes
        val isShortRecord = payloadLen <= 0xFF
        val headerSize = if (isShortRecord) 4 else 7
        val totalLen = headerSize + payloadLen
        require(totalLen <= MAX_NFC_PAYLOAD_BYTES) {
            "NFC NDEF contact payload exceeds $MAX_NFC_PAYLOAD_BYTES bytes ($totalLen)"
        }

        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        buf.put(if (isShortRecord) HEADER_SHORT_URI else HEADER_LONG_URI)
        buf.put(TYPE_LEN_URI)
        if (isShortRecord) {
            buf.put(payloadLen.toByte())
        } else {
            buf.putInt(payloadLen)
        }
        buf.put(TYPE_URI)
        buf.put(URI_PREFIX_NONE)
        buf.put(uriBytes)
        return buf.array()
    }

    /**
     * Extracts the canonical `omnimesh://c/v1/...` URI string from an NDEF byte array without needing
     * Android NFC classes, enabling seamless static-QR / copy-paste fallback interoperability.
     */
    public fun extractContactUri(ndefBytes: ByteArray): String {
        require(ndefBytes.size in 6..MAX_NFC_PAYLOAD_BYTES) {
            "Invalid NFC NDEF message size: ${ndefBytes.size}"
        }
        val header = ndefBytes[0]
        val isShort = header == HEADER_SHORT_URI
        val isLong = header == HEADER_LONG_URI
        require(isShort || isLong) {
            "Unsupported NDEF record header: 0x${(header.toInt() and 0xFF).toString(16)}"
        }
        require(ndefBytes[1] == TYPE_LEN_URI) { "Unsupported NDEF type length" }

        val payloadLen: Int
        val typeOffset: Int
        if (isShort) {
            payloadLen = ndefBytes[2].toInt() and 0xFF
            typeOffset = 3
        } else {
            require(ndefBytes.size >= 8) { "Truncated long NDEF header" }
            payloadLen = ByteBuffer.wrap(ndefBytes, 2, 4).order(ByteOrder.BIG_ENDIAN).int
            typeOffset = 6
        }

        val payloadStart = typeOffset + 1
        require(payloadLen in 2..MAX_NFC_PAYLOAD_BYTES && ndefBytes.size == payloadStart + payloadLen) {
            "Invalid NDEF payload length: $payloadLen"
        }
        require(ndefBytes[typeOffset] == TYPE_URI) { "Expected NDEF RTD-URI ('U') record type" }
        require(ndefBytes[payloadStart] == URI_PREFIX_NONE) { "Expected raw URI identifier code 0x00" }
        return String(ndefBytes, payloadStart + 1, payloadLen - 1, Charsets.UTF_8)
    }

    /**
     * Decodes and cryptographically validates an NDEF contact tag payload (`key_id`, key lengths,
     * non-zero X25519 key, display name bounds).
     */
    public fun decodeAndValidateContactNdef(
        crypto: CryptoBackend,
        ndefBytes: ByteArray,
    ): ContactCardData {
        val uri = extractContactUri(ndefBytes)
        return ContactCardUriCodec.decodeAndValidateUri(crypto, uri)
    }
}
