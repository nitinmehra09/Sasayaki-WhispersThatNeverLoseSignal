package com.omnimesh.core.service

/**
 * Typed result returned by [MessagingService] commands so callers can render explicit
 * error, validation, and consent states without relying on uncaught exceptions.
 *
 * Draft contract (Phase 0 `B0.2`) — pending Person A review and joint `AB0.2` freeze.
 */
public sealed interface ServiceResult<out T> {
    public data class Success<T>(
        val value: T,
    ) : ServiceResult<T>

    public data class Failure(
        val error: ServiceError,
    ) : ServiceResult<Nothing>
}

/**
 * Explicit disclosure prompts required before enabling opt-in internet capabilities.
 */
public enum class DisclosureType {
    /** Plain-language explanation of global reach vs IP, timing, and relay metadata exposure. */
    INTERNET_FIRST_USE,

    /** Separate opt-in explaining IP exposure, data usage, and battery cost of relaying for others. */
    BRIDGE_OPT_IN,
}

/**
 * Structured error taxonomy for [MessagingService] commands.
 */
public sealed interface ServiceError {
    public data class InvalidInput(
        val reason: String,
    ) : ServiceError

    public data class ContactNotFound(
        val contactId: ContactId,
    ) : ServiceError

    public data class ContactBlocked(
        val contactId: ContactId,
    ) : ServiceError

    public data class FingerprintMismatch(
        val contactId: ContactId,
    ) : ServiceError

    public data class MessageNotFound(
        val messageId: MessageId,
    ) : ServiceError

    public data class MessageTooLarge(
        val actualBytes: Int,
        val maxBytes: Int,
    ) : ServiceError

    public data class DisclosureRequired(
        val disclosureType: DisclosureType,
    ) : ServiceError

    public data class InvalidRelayUrl(
        val relayUrl: String,
    ) : ServiceError

    public data object ServiceWiped : ServiceError

    public data class StorageFailure(
        val reason: String,
    ) : ServiceError

    public data class Unexpected(
        val reason: String,
    ) : ServiceError
}
