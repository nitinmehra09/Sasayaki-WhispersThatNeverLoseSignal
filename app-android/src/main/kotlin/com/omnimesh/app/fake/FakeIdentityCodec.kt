package com.omnimesh.app.fake

import com.omnimesh.core.service.IdentitySummary
import com.omnimesh.core.service.MessagingServiceContractRules
import java.security.MessageDigest
import java.util.Base64

internal data class ParsedFakeCard(
    val displayName: String,
    val ed25519Hex: String,
    val x25519Hex: String,
)

/**
 * Deterministic identity, fingerprint, and ContactCard URI helper for [FakeMessagingService].
 */
internal object FakeIdentityCodec {
    fun createIdentitySummary(
        displayName: String,
        generation: Int,
    ): IdentitySummary {
        val edHex = deterministicHex(32, "local-ed-$generation")
        val xHex = deterministicHex(32, "local-x-$generation")
        val keyId = deriveKeyIdHex(edHex, xHex)
        return IdentitySummary(
            displayName = displayName,
            ed25519PublicKeyHex = edHex,
            x25519PublicKeyHex = xHex,
            keyId = keyId,
            fingerprint = deriveFingerprint(edHex, xHex),
            contactCardPayload = encodeContactCardPayload(displayName, edHex, xHex, keyId),
        )
    }

    fun encodeContactCardPayload(
        displayName: String,
        ed25519Hex: String,
        x25519Hex: String,
        keyIdHex: String,
    ): String {
        val raw = "1|$displayName|$ed25519Hex|$x25519Hex|$keyIdHex".encodeToByteArray()
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        return MessagingServiceContractRules.CONTACT_CARD_URI_PREFIX + encoded
    }

    fun parseContactCardPayload(payload: String): ParsedFakeCard? {
        val decoded =
            if (MessagingServiceContractRules.isValidContactCardUri(payload)) {
                val encoded = payload.trim().removePrefix(MessagingServiceContractRules.CONTACT_CARD_URI_PREFIX)
                runCatching { Base64.getUrlDecoder().decode(encoded).decodeToString() }.getOrNull()
            } else {
                null
            }
        val parts = decoded?.split('|')
        val valid =
            parts != null &&
                parts.size == 5 &&
                parts[0] == "1" &&
                MessagingServiceContractRules.isValidDisplayName(parts[1]) &&
                MessagingServiceContractRules.isLowerHexOfLength(
                    parts[2],
                    MessagingServiceContractRules.PUBLIC_KEY_HEX_LENGTH,
                ) &&
                MessagingServiceContractRules.isLowerHexOfLength(
                    parts[3],
                    MessagingServiceContractRules.PUBLIC_KEY_HEX_LENGTH,
                )
        return if (valid) {
            val validParts = requireNotNull(parts)
            ParsedFakeCard(validParts[1].trim(), validParts[2], validParts[3])
        } else {
            null
        }
    }

    fun deriveKeyIdHex(
        edHex: String,
        xHex: String,
    ): String =
        sha256("omnimesh.v1.keyid".encodeToByteArray() + hexToBytes(edHex) + hexToBytes(xHex))
            .copyOfRange(0, 8)
            .toHexLower()

    fun deriveFingerprint(
        edHex: String,
        xHex: String,
    ): String {
        val digestHex =
            sha256("omnimesh.v1.fingerprint".encodeToByteArray() + hexToBytes(edHex) + hexToBytes(xHex))
                .copyOfRange(0, 15)
                .toHexLower()
                .uppercase()
        return digestHex.chunked(MessagingServiceContractRules.FINGERPRINT_GROUP_SIZE).joinToString(separator = "-")
    }

    fun deterministicHex(
        byteLength: Int,
        seed: String,
    ): String = sha256(seed.encodeToByteArray()).copyOfRange(0, byteLength).toHexLower()

    private fun sha256(input: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(input)

    private fun ByteArray.toHexLower(): String = joinToString(separator = "") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
}
