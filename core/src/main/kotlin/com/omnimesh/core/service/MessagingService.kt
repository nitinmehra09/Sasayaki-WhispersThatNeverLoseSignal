package com.omnimesh.core.service

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * App-facing messaging service boundary between `app-android/` and the portable OmniMesh `core/`.
 *
 * Supports both an in-memory fake implementation (`B1.1`) and the real core implementation (`A1.1`/`B1.3`)
 * without exposing transport, storage, or cryptographic internals to the UI layer.
 *
 * Draft contract (Phase 0 `B0.2`) — pending Person A review and joint `AB0.2` freeze.
 * Full semantics are documented in `docs/contracts/messaging-service.md`.
 */
public interface MessagingService {
    /** Local device identity card, or `null` before initialization or after panic wipe. */
    public val localIdentity: StateFlow<IdentitySummary?>

    /** Primary accepted conversations ordered by recent activity. */
    public val conversations: StateFlow<List<ConversationSummary>>

    /** Known contacts (accepted and blocked) with verification and key-change state. */
    public val contacts: StateFlow<List<ContactRecord>>

    /** Unknown senders held in requests until accepted or blocked. */
    public val messageRequests: StateFlow<List<ContactRecord>>

    /** Live transport availability, peer counts, and outbound queue totals. */
    public val meshStatus: StateFlow<MeshStatus>

    /** Global opt-in internet mode, disclosure status, and editable Nostr relay list. */
    public val internetConsent: StateFlow<InternetConsentState>

    /** Current state of the panic-wipe sequence. */
    public val wipeState: StateFlow<WipeState>

    /** Starts core processing and enabled transports. Idempotent if already running. */
    public suspend fun start(): ServiceResult<Unit>

    /** Stops transports cleanly while preserving durable queue and persisted state. */
    public suspend fun stop(): ServiceResult<Unit>

    /** Updates the local display name reflected in the shareable contact card. */
    public suspend fun setDisplayName(displayName: String): ServiceResult<IdentitySummary>

    /** Imports a static QR or copy/paste contact card, flagging key changes if keys differ. */
    public suspend fun importContactCard(cardPayload: String): ServiceResult<ContactRecord>

    /** Adds a contact using copy/pasted Ed25519 and X25519 public keys in UNVERIFIED state. */
    public suspend fun addContactManually(
        displayName: String,
        ed25519PublicKeyHex: String,
        x25519PublicKeyHex: String,
    ): ServiceResult<ContactRecord>

    /** Marks a contact VERIFIED only if [confirmedFingerprint] matches the stored fingerprint. */
    public suspend fun markContactVerified(
        contactId: ContactId,
        confirmedFingerprint: String,
    ): ServiceResult<ContactRecord>

    /** Resolves a key-change warning by accepting the new key (as UNVERIFIED) or rejecting/blocking it. */
    public suspend fun acknowledgeKeyChange(
        contactId: ContactId,
        acceptNewKey: Boolean,
    ): ServiceResult<ContactRecord>

    /** Promotes an unknown sender from [messageRequests] into accepted [contacts]. */
    public suspend fun acceptMessageRequest(contactId: ContactId): ServiceResult<ContactRecord>

    /** Blocks a contact or message request sender. */
    public suspend fun blockContact(contactId: ContactId): ServiceResult<Unit>

    /** Unblocks a previously blocked contact. */
    public suspend fun unblockContact(contactId: ContactId): ServiceResult<Unit>

    /** Observes chronological messages for [contactId]. */
    public fun observeMessages(contactId: ContactId): Flow<List<ChatMessage>>

    /**
     * Persists an outbound message durably BEFORE attempting any transport send (save-before-send)
     * and enqueues it for eligible routes.
     */
    public suspend fun sendMessage(
        contactId: ContactId,
        body: String,
    ): ServiceResult<ChatMessage>

    /** Triggers an idempotent retry for an existing queued/waiting message. */
    public suspend fun retryMessage(messageId: MessageId): ServiceResult<Unit>

    /** Clears the unread count for [contactId]. */
    public suspend fun markConversationRead(contactId: ContactId): ServiceResult<Unit>

    /** Deletes local chat history messages for [contactId] while keeping the contact and identity intact. */
    public suspend fun clearConversation(contactId: ContactId): ServiceResult<Unit> = ServiceResult.Success(Unit)

    /** Deletes all local chat history messages across all conversations while keeping identity and contacts. */
    public suspend fun clearAllChatHistory(): ServiceResult<Unit> = ServiceResult.Success(Unit)

    /**
     * Changes the global [InternetMode].
     * Enforces first-use and bridge disclosure gates on enable, and immediate socket/subscription
     * shutdown with local queue preservation when set to [InternetMode.OFF].
     */
    public suspend fun setInternetMode(
        mode: InternetMode,
        acknowledgedFirstUseDisclosure: Boolean = false,
        acknowledgedBridgeDisclosure: Boolean = false,
        autoOffDurationMillis: Long? = null,
    ): ServiceResult<InternetConsentState>

    /** Fast-path one-tap internet disable for the persistent notification and quick toggle. */
    public suspend fun disableInternetImmediately(): ServiceResult<Unit>

    /** Validates and updates the user-editable Nostr relay URL list without opening sockets if OFF. */
    public suspend fun updateNostrRelays(relayUrls: List<String>): ServiceResult<List<String>>

    /**
     * Executes panic wipe after the UI's cancellable 3-second countdown completes.
     * Implementations MUST delete the Keystore wrapping key before cleaning up database/files.
     */
    public suspend fun requestPanicWipe(): ServiceResult<Unit>
}
