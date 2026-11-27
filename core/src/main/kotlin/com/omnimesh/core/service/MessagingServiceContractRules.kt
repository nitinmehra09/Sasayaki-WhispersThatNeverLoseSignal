package com.omnimesh.core.service

/**
 * Shared validation constants and pure-Kotlin helpers agreed during Phase 0 `AB0.1`
 * between Person A (`docs/phase-0-a-review-notes.md`) and Person B (`docs/phase-0-b-review-notes.md`).
 *
 * Used by both Person B's fake `MessagingService` (`B1.1`) and Person A's real core (`A1.1`)
 * once frozen in `AB0.2`.
 */
public object MessagingServiceContractRules {
    /** Max UTF-8 bytes for a Phase 1 chat body (`InnerMessage <= 4,091` B inside 4,096 B bucket). */
    public const val MAX_CHAT_TEXT_BYTES: Int = 3_584

    /** Max UTF-8 bytes for a display name in `ContactCard` and local identity. */
    public const val MAX_DISPLAY_NAME_BYTES: Int = 64

    /** Static QR / copy-paste ContactCard URI prefix (`omnimesh://c/v1/<base64url-no-padding>`). */
    public const val CONTACT_CARD_URI_PREFIX: String = "omnimesh://c/v1/"

    /** Elapsed milliseconds after send before `Sent` transitions to `SentUnconfirmed`. */
    public const val RECEIPT_WAIT_UNCONFIRMED_MS: Long = 60_000L

    /** Canonical hex string lengths at the `MessagingService` boundary. */
    public const val MESSAGE_ID_HEX_LENGTH: Int = 32
    public const val PUBLIC_KEY_HEX_LENGTH: Int = 64
    public const val KEY_ID_HEX_LENGTH: Int = 16

    /** 120-bit fingerprint rendered as 6 groups of 5 uppercase hex chars (30 hex chars total). */
    public const val FINGERPRINT_HEX_LENGTH: Int = 30
    public const val FINGERPRINT_GROUP_SIZE: Int = 5

    /** Default user-editable seed relays proposed by Person B in `AB0.1` (never contacted while OFF). */
    public val DEFAULT_SEED_NOSTR_RELAYS: List<String> =
        listOf(
            "wss://relay.damus.io",
            "wss://nos.lol",
            "wss://relay.primal.net",
        )

    public fun isWithinChatTextLimit(body: String): Boolean {
        val byteCount = body.encodeToByteArray().size
        return body.isNotBlank() && byteCount in 1..MAX_CHAT_TEXT_BYTES
    }

    public fun isValidDisplayName(displayName: String): Boolean {
        val trimmed = displayName.trim()
        val byteCount = trimmed.encodeToByteArray().size
        val hasControlChars = trimmed.any { it.isISOControl() }
        return byteCount in 1..MAX_DISPLAY_NAME_BYTES && !hasControlChars
    }

    public fun isLowerHexOfLength(
        value: String,
        expectedLength: Int,
    ): Boolean = value.length == expectedLength && value.all { it in '0'..'9' || it in 'a'..'f' }

    public fun isCanonicalMessageId(id: MessageId): Boolean = isLowerHexOfLength(id.value, MESSAGE_ID_HEX_LENGTH)

    public fun isCanonicalContactId(id: ContactId): Boolean = isLowerHexOfLength(id.value, PUBLIC_KEY_HEX_LENGTH)

    public fun isValidContactCardUri(uri: String): Boolean {
        val trimmed = uri.trim()
        if (!trimmed.startsWith(CONTACT_CARD_URI_PREFIX)) return false
        val payload = trimmed.removePrefix(CONTACT_CARD_URI_PREFIX)
        return payload.isNotEmpty() && payload.all { it.isBase64UrlNoPadChar() }
    }

    /**
     * Normalizes a user-entered fingerprint by stripping whitespace/hyphens and uppercasing.
     * Returns `null` if the normalized value is not exactly 30 hexadecimal characters.
     */
    public fun normalizeFingerprint(raw: String): String? {
        val compact = raw.filterNot { it.isWhitespace() || it == '-' }.uppercase()
        val valid =
            compact.length == FINGERPRINT_HEX_LENGTH &&
                compact.all { it in '0'..'9' || it in 'A'..'F' }
        return if (valid) {
            compact.chunked(FINGERPRINT_GROUP_SIZE).joinToString(separator = "-")
        } else {
            null
        }
    }

    /**
     * Constant-time comparison of two normalized 120-bit fingerprints.
     */
    public fun fingerprintsMatch(
        expected: String,
        candidate: String,
    ): Boolean {
        val normalizedExpected = normalizeFingerprint(expected)
        val normalizedCandidate = normalizeFingerprint(candidate)
        return if (normalizedExpected == null || normalizedCandidate == null) {
            false
        } else {
            var diff = normalizedExpected.length xor normalizedCandidate.length
            for (index in normalizedExpected.indices) {
                diff = diff or (normalizedExpected[index].code xor normalizedCandidate[index].code)
            }
            diff == 0
        }
    }

    /**
     * Validates a Nostr relay URL (`wss://host[:port][/path]` without whitespace).
     */
    public fun isValidNostrRelayUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("wss://") || trimmed.any { it.isWhitespace() }) return false
        val remainder = trimmed.removePrefix("wss://")
        val hostPort = remainder.substringBefore('/')
        val host = hostPort.substringBefore(':')
        return host.isNotEmpty() && !host.startsWith('.') && !host.endsWith('.')
    }

    private fun Char.isBase64UrlNoPadChar(): Boolean =
        this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this == '-' || this == '_'
}
