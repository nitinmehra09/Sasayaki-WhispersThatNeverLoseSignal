# `MessagingService` Contract Specification (Draft — Phase 0 `B0.2`)

> **Owner:** Person B (Android and radio)  
> **Status:** `DRAFT — awaiting Person A review and joint AB0.2 freeze`  
> **Kotlin Source of Truth (pure Kotlin, zero Android imports):** [`core/src/main/kotlin/com/omnimesh/core/service/MessagingService.kt`](../../core/src/main/kotlin/com/omnimesh/core/service/MessagingService.kt)  
> **Related Contracts:** Wire format (`A0.1`), `Transport` (`A0.1`), Storage interfaces (`A0.2`), `KeyStore` (`A0.2`)

## 1. Purpose and Boundaries

`MessagingService` is the single app-facing boundary between `app-android/` (Compose UI, permissions, connected-device foreground service, notification actions, red Internet Mode theme) and the portable OmniMesh messaging core (`core/`).

Design requirements:
- **Transport-agnostic UI:** UI screens never talk directly to BLE, Nostr, SQLCipher, or Keystore APIs.
- **Fake-ready and real-ready:** Person B can implement an in-memory fake `MessagingService` in `B1.1` to test all UI states (queued, waiting-internet-off, sent, sent-unconfirmed, delivered, requests, key-change warnings, red Internet Mode, panic wipe) before Person A's real core (`A1.1`), durable storage (`A1.3`), and Nostr (`A1.4`) are wired in `B1.3`/`B1.4`.
- **Portable core:** All contract types live in `:core` (`com.omnimesh.core.service`) with zero `android.*` or `java.*` imports so the contract stays Kotlin Multiplatform (KMP)-ready for Phase 3.

---

## 2. Observable State (`StateFlow` / `Flow`)

Every UI surface subscribes to immutable snapshots emitted by `MessagingService`:

| Property / Method | Type | Purpose & UI Consumer |
| --- | --- | --- |
| `localIdentity` | `StateFlow<IdentitySummary?>` | Own display name, Ed25519 + X25519 public keys, reserved `keyId`, short fingerprint, and static QR/copy-paste contact card payload. `null` before initialization or after panic wipe. |
| `conversations` | `StateFlow<List<ConversationSummary>>` | Chat list ordered by recent activity, including unread counts, pending outbound counts, and last preview. Excludes `BLOCKED` and unaccepted `MESSAGE_REQUEST` senders. |
| `contacts` | `StateFlow<List<ContactRecord>>` | All known contacts (`CONTACT` and `BLOCKED`) with verification status (`UNVERIFIED`, `VERIFIED`, `KEY_CHANGED`) and fingerprint. |
| `messageRequests` | `StateFlow<List<ContactRecord>>` | Unknown senders placed in requests (`ContactRelation.MESSAGE_REQUEST`) pending user Accept or Block. |
| `meshStatus` | `StateFlow<MeshStatus>` | Always-visible status banner & Android foreground notification data: per-transport availability, active BLE peer count, connected Nostr relay count, and total queued outbound count. |
| `internetConsent` | `StateFlow<InternetConsentState>` | Global Internet Mode (`OFF`, `OWN_MESSAGES`, `BRIDGE`), first-use and bridge disclosure acknowledgement flags, optional auto-off deadline, user-editable Nostr relay URLs, and shutdown-in-progress flag. Drives the app-wide Material 3 red alert theme and notification style. |
| `wipeState` | `StateFlow<WipeState>` | Panic-wipe progress (`IDLE`, `WIPING`, `COMPLETED`, `FAILED`). |
| `observeMessages(contactId)` | `Flow<List<ChatMessage>>` | Chronological messages for a single conversation, carrying `deliveryState`, `transportsUsed` (including whether Internet was used for the red-mode message badge), and sender verification status. |

---

## 3. Commands and Behavioral Semantics

All commands are `suspend` functions returning `ServiceResult<T>` (`Success(value)` or `Failure(error: ServiceError)`) so callers can render explicit UI feedback without uncaught exceptions.

### 3.1 Lifecycle
- `start(): ServiceResult<Unit>` — Initializes identity/storage if needed and starts enabled transports. Calling `start()` when already started is idempotent.
- `stop(): ServiceResult<Unit>` — Cleanly stops transports while preserving durable queue and persisted state.

### 3.2 Identity & Contacts
- `setDisplayName(displayName: String): ServiceResult<IdentitySummary>` — Trims and validates non-blank display name; updates local contact card payload.
- `importContactCard(cardPayload: String): ServiceResult<ContactRecord>` — Parses a static QR or copy/paste contact card (exact encoding aligned with `A0.1` once frozen). If the contact already exists with a different key, marks `VerificationStatus.KEY_CHANGED` and retains `previousKeyId` so the UI displays a key-change warning.
- `addContactManually(displayName: String, ed25519PublicKeyHex: String, x25519PublicKeyHex: String): ServiceResult<ContactRecord>` — Copy/paste fallback adding a contact in `VerificationStatus.UNVERIFIED` state.
- `markContactVerified(contactId: ContactId, confirmedFingerprint: String): ServiceResult<ContactRecord>` — Verifies `confirmedFingerprint` matches the contact's current fingerprint before transitioning to `VerificationStatus.VERIFIED`. Rejects mismatched fingerprints with `ServiceError.FingerprintMismatch`.
- `acknowledgeKeyChange(contactId: ContactId, acceptNewKey: Boolean): ServiceResult<ContactRecord>` — Lets the user explicitly accept a changed contact key (resetting to `UNVERIFIED` until re-verified by fingerprint) or keep the contact blocked/flagged.
- `acceptMessageRequest(contactId: ContactId): ServiceResult<ContactRecord>` — Promotes a `MESSAGE_REQUEST` sender to `ContactRelation.CONTACT` (`VerificationStatus.UNVERIFIED`).
- `blockContact(contactId: ContactId): ServiceResult<Unit>` / `unblockContact(contactId: ContactId): ServiceResult<Unit>` — Suppresses display and auto-acceptance for blocked senders.

### 3.3 Messaging & Delivery States
- `sendMessage(contactId: ContactId, body: String): ServiceResult<ChatMessage>`
  - **Save-before-send invariant:** The message MUST be durably persisted in the outbound queue (visible immediately in `observeMessages` as `DeliveryState.Queued` or `DeliveryState.WaitingInternetOff`) **before** any transport send is attempted.
  - Rejects empty bodies (`ServiceError.InvalidInput`), blocked contacts (`ServiceError.ContactBlocked`), or payloads exceeding the frozen nominal 4 KB message cap (`ServiceError.MessageTooLarge`).
- `retryMessage(messageId: MessageId): ServiceResult<Unit>` — Idempotent manual retry trigger for a queued/waiting message. Never duplicates the message ID or payload.
- `markConversationRead(contactId: ContactId): ServiceResult<Unit>` — Resets unread counter for the thread.

#### Delivery State Machine

| State | Meaning | Required UI Presentation |
| --- | --- | --- |
| `Queued` | Saved locally in store-and-forward queue; eligible local or opted-in routes exist or are pending discovery. | "Queued" |
| `WaitingInternetOff` | Saved locally; Internet Mode is `OFF` and no eligible local route is currently available. Message stays queued for local delivery if a local peer appears. | `"Waiting: internet mode is off"` |
| `Sent(transport, sentAtEpochMillis)` | Handed off to a transport; awaiting delivery receipt. | `"Sent via <transport>"` + transport icon |
| `SentUnconfirmed(transport, sentAtEpochMillis)` | Sent on a route without a verified delivery receipt (e.g., one-way route or receipt window elapsed). | `"Sent, unconfirmed"` + transport icon |
| `Delivered(transport, deliveredAtEpochMillis)` | Confirmed **only** after verifying a recipient-signed, sender-encrypted delivery receipt. | `"Delivered"` + transport icon |
| `Expired(expiredAtEpochMillis)` | Message expiry reached before confirmed delivery. | `"Expired"` |
| `Failed(reason)` | Non-recoverable local validation or state failure. | Human-readable failure reason |

**Transport history rule:** `ChatMessage.transportsUsed` records every transport that carried the message (outbound or inbound). If `TransportKind.INTERNET_NOSTR` is present (`hasInternetTransport == true`), the chat UI MUST render the internet icon on that message even after Internet Mode is turned off.

### 3.4 Global Internet Consent, Bridge Mode & Relays
- `setInternetMode(mode: InternetMode, acknowledgedFirstUseDisclosure: Boolean = false, acknowledgedBridgeDisclosure: Boolean = false, autoOffDurationMillis: Long? = null): ServiceResult<InternetConsentState>`
  - **Default:** `InternetMode.OFF`.
  - **First-use disclosure:** Transitioning from `OFF` to `OWN_MESSAGES` or `BRIDGE` when `hasAcknowledgedFirstUseDisclosure == false` and `acknowledgedFirstUseDisclosure == false` MUST fail with `ServiceError.DisclosureRequired(DisclosureType.INTERNET_FIRST_USE)` and MUST NOT open any internet socket.
  - **Bridge disclosure:** Transitioning to `BRIDGE` when `hasAcknowledgedBridgeDisclosure == false` and `acknowledgedBridgeDisclosure == false` MUST fail with `ServiceError.DisclosureRequired(DisclosureType.BRIDGE_OPT_IN)` and MUST NOT enable bridging.
  - **No per-message prompts:** Once enabled globally, messages use eligible internet routes without per-message confirmation dialogs.
  - **Instant shutdown:** Setting `InternetMode.OFF` MUST immediately stop internet sends, receives, and relaying (including queued fragments), close internet sockets and Nostr subscriptions, and keep queued messages eligible for local transports.
- `disableInternetImmediately(): ServiceResult<Unit>` — Equivalent to `setInternetMode(InternetMode.OFF)`. Designed for the persistent Android notification's one-tap `"Turn off"` action and the main-screen quick toggle.
- `updateNostrRelays(relayUrls: List<String>): ServiceResult<List<String>>` — Validates (`wss://` URLs; rejects empty/malformed entries) and persists the user-editable Nostr relay list. If Internet Mode is currently `OFF`, updating the list MUST NOT open any network connections.

### 3.5 Panic Wipe
- `requestPanicWipe(): ServiceResult<Unit>`
  - Invoked by the UI **only** after the triple-tap logo trigger and completion of the cancellable 3-second `"Wiping... tap to cancel"` countdown.
  - Required execution order (aligned with `A0.2` `KeyStore` contract):
    1. Set `wipeState = WipeState.WIPING`.
    2. Immediately stop all transports and close any internet sockets/subscriptions.
    3. Delete the Android Keystore wrapping key **first** (immediately rendering wrapped identity keys and encrypted database key unreadable).
    4. Remove database files, preferences, and in-memory state (`contacts`, `conversations`, `localIdentity`).
    5. Reset `internetConsent` to `InternetMode.OFF` and set `wipeState = WipeState.COMPLETED`.

---

## 4. Resolved Alignment Decisions (`AB0.1` with Person A)

All 7 open questions were answered by Person A in `docs/phase-0-a-review-notes.md` §2 and accepted by Person B (`docs/phase-0-b-review-notes.md` §1.2), pending final `AB0.2` freeze:

1. **ID & Key Representations:** Keep typed lowercase-hex `value class` wrappers at the `MessagingService` boundary (`MessageId` = 32 hex chars, `ContactId` = 64 hex chars Ed25519 pubkey, `keyId` = 16 hex chars, Ed25519/X25519 pubkeys = 64 hex chars); internal wire/crypto/storage layers use immutable `Bytes`.
2. **Static QR Contact Card Format:** `omnimesh://c/v1/<Base64UrlNoPadding(ContactCard Protobuf bytes)>` (`card_version = 1`, `display_name` 1..64 UTF-8 bytes, 32B `ed25519_pk`, 32B `x25519_pk`, 8B `key_id`).
3. **Short Fingerprint Format:** First 15 bytes (120 bits) of `SHA-256("omnimesh.v1.fingerprint" || ed25519_pk || x25519_pk)` formatted as 6 groups of 5 uppercase hex chars (`XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX`), normalized for case/whitespace/hyphens before constant-time comparison.
4. **Max Plaintext Message Length:** `MAX_CHAT_TEXT_BYTES = 3,584` UTF-8 bytes (guarantees `InnerMessage <= 4,091` B inside the `4,096`-byte padding bucket).
5. **`Sent -> SentUnconfirmed` Transition Rule:** Triggered when `TransportCost.isOneWay == true` OR `60_000` ms (60 seconds) elapse after send without a verified `DELIVERY_RECEIPT` (retries continue until expiry or `Delivered`).
6. **Auto-Off Timer Ownership:** Enforced inside `:core` via injectable `Clock` and persisted `autoOffAtEpochMillis` in `SettingsStore`; Android foreground service keeps the process alive and invokes `disableInternetImmediately()` on notification `"Turn off"` action tap.
7. **Post-Wipe Recovery Behavior:** After `WipeState.Completed` (`localIdentity == null`), calling `start()` cleanly provisions a fresh Android Keystore wrapping key, fresh SQLCipher DB key, and fresh identity without requiring a process kill/crash.
