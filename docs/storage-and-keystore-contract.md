# OmniMesh Storage and KeyStore Contract (Phase 0 Draft — v0.1)

> **Status:** Draft by Person A (**A0.2**), aligned during **AB0.1** with Person B's `MessagingService` contract — pending dual approval (**AB0.2**).
> **Kotlin Sources of Truth (pure Kotlin, zero Android imports):**
> - [`core/src/main/kotlin/com/omnimesh/core/store/StorageModels.kt`](../core/src/main/kotlin/com/omnimesh/core/store/StorageModels.kt)
> - [`core/src/main/kotlin/com/omnimesh/core/store/StorageContracts.kt`](../core/src/main/kotlin/com/omnimesh/core/store/StorageContracts.kt)
> - [`core/src/main/kotlin/com/omnimesh/core/crypto/KeyStoreContract.kt`](../core/src/main/kotlin/com/omnimesh/core/crypto/KeyStoreContract.kt)
> **Ownership:** Person A owns both the pure-Kotlin core contracts (`core/store/`, `core/crypto/`) and the Android Room/SQLCipher + Android Keystore implementations (`app-android/`). Person B wires the implementations into the Android app shell via `MessagingService` (defined in **B0.2**).
> **Scope:** Covers two of the five frozen Phase 0 contracts: **Storage interfaces** (`MessageStore`, `QueueStore`, `SeenCache`, `ContactStore`, plus persisted `SettingsStore`) and **`KeyStore`**, along with the verified Android/JVM library compatibility report.

---

## 1. Consistency, Persistence, and Wipe Guarantees

### 1.1 Persisted vs. Ephemeral State

| Data Category | Persisted in Encrypted DB / KeyStore? | Restart Behavior |
| --- | --- | --- |
| Device identity keys (Ed25519 + X25519 + `key_id`) | **Yes** (Keystore-wrapped blob) | Unwrapped on startup using Android Keystore master key |
| Random SQLCipher database key (32 bytes) | **Yes** (Keystore-wrapped blob) | Unwrapped to open Room/SQLCipher, then zeroized in memory |
| Contacts, trust state (`UNVERIFIED`/`VERIFIED`/`KEY_CHANGED`/`BLOCKED`), key IDs | **Yes** (`ContactStore`) | Reloaded immediately |
| Chat history, Message Requests, and `DeliveredMarker`s | **Yes** (`MessageStore`) | Reloaded immediately; late fragments hit `DeliveredMarker` and drop |
| Outbound queue entries & pre-built encrypted wire fragments | **Yes** (`QueueStore`) | Stale `IN_FLIGHT` marks reset to `QUEUED`; non-expired entries resume retry |
| Partial inbound fragments & reassembly metadata | **Yes** (`MessageStore`) | Expired assemblies (`> 10 min` or expired header) pruned; active ones resume |
| Expiring `SeenCache` entries `(msg_id, frag_index) -> digest` | **Yes** (`SeenCache`) | Expired entries pruned on startup; surviving entries prevent post-restart loops |
| Settings (`InternetMode`, disclosure accepted, bridge opt-in, Nostr relay list) | **Yes** (`SettingsStore`) | Reloaded; `InternetMode` defaults to `OFF` on fresh install |
| Live BLE connections & ephemeral peer table (`PeerId`) | **No** (in-memory only) | Rebuilt dynamically when transports start |

### 1.2 Save-Before-Send Invariant
1. When the user sends a message (or core generates a signed delivery receipt), the core signs, compresses/pads, encrypts, and canonically fragments the envelope **once**.
2. `QueueStore.enqueueOutboundAtomic(messageRecord, queueEntry, wireFragments)` commits the chat record, outbound queue entry (`status = QUEUED`), and all immutable pre-built `wireFragments` in a **single ACID database transaction**.
3. The router MUST NEVER call `Transport.send()` for an outbound message before step 2 has committed cleanly to durable storage.
4. If the process crashes immediately after `enqueueOutboundAtomic()` returns (before or during radio/internet transmission), restart recovery reloads the persisted `QUEUED` entry and transmits the identical fragments.

### 1.3 Idempotent Retry Invariant
1. Retries ALWAYS transmit the **exact same persisted wire fragments** (`msg_id`, `eph_pk`, ciphertext, and fragment boundaries never change across retries).
2. Delivery status transitions are **strictly monotonic**:
   - `QUEUED -> SENT_UNCONFIRMED -> DELIVERED_CONFIRMED`
   - `QUEUED -> EXPIRED` or `SENT_UNCONFIRMED -> EXPIRED`
   - `DELIVERED_CONFIRMED` is terminal and sticky: late retry callbacks, duplicate sends, or expiry sweeps MUST NEVER downgrade `DELIVERED_CONFIRMED` back to `QUEUED`, `SENT_UNCONFIRMED`, or `EXPIRED`.
3. Applying a verified `DELIVERY_RECEIPT` is idempotent: receiving the same receipt twice over BLE and Nostr keeps the message in `DELIVERED_CONFIRMED` and removes pending retry work without error.

### 1.4 Restart Recovery Sequence (Ordered)
On app/service startup (after `KeyStore` opens the encrypted database):
1. Check for interrupted panic wipe (see §4.2 step 4); if detected, finish deleting leftover files and stop before opening DB.
2. Open Room/SQLCipher using the Keystore-unwrapped 32-byte DB key, then immediately zeroize the plaintext DB key buffer.
3. Run `SeenCache.pruneExpired(nowWallMs)` and `MessageStore.pruneExpiredPartials(nowWallMs)`.
4. Run `MessageStore.pruneExpiredDeliveredMarkers(nowWallMs)` (keep markers at least until `expires_at_ms + CLOCK_SKEW_GRACE_MS` so late fragments are still suppressed).
5. Run `QueueStore.recoverAfterRestart(nowWallMs)`:
   - Mark any `expires_at_ms < nowWallMs` entries as `EXPIRED` and drop their pending transmit payloads.
   - Reset any `IN_FLIGHT` attempt flags back to `QUEUED` (preserving `SENT_UNCONFIRMED` if already sent on at least one transport) with immediate retry eligibility.
6. Read persisted `SettingsStore` (`InternetMode` defaults to `OFF` if uninitialized) and start only enabled transports.

---

## 2. Core Storage Interface Contracts (`core/store`)

All interfaces below reside in pure Kotlin (`com.omnimesh.core.store`) with **zero Android/Room imports**, allowing both in-memory Phase 1 implementations (**A1.1** / simulator **A1.2**) and Android Room/SQLCipher implementations (**A1.3**) to satisfy the exact same contract and test suite.

### 2.1 Shared Data Models

```kotlin
package com.omnimesh.core.store

import com.omnimesh.core.transport.InternetMode
import com.omnimesh.core.transport.TransportId
import kotlinx.coroutines.flow.Flow

enum class MessageDirection { OUTBOUND, INBOUND }

enum class DeliveryStatus {
    QUEUED,
    SENT_UNCONFIRMED,
    DELIVERED_CONFIRMED,
    EXPIRED,
}

enum class ContactTrustState {
    UNKNOWN_REQUEST,  // Inbound message from unknown sender; isolated in Requests
    UNVERIFIED,       // Added via QR/copy-paste or accepted request; fingerprint not yet verified
    VERIFIED,         // Out-of-band fingerprint comparison confirmed by user
    KEY_CHANGED,      // Previously known contact presented a different key; triggers warning
    BLOCKED,          // Silenced; incoming frames dropped without receipts
}

data class StoredMessage(
    val msgId: ByteArray,                   // 16 bytes, primary key
    val conversationPeerEd25519Pk: ByteArray, // 32 bytes
    val direction: MessageDirection,
    val text: String,
    val replyToMsgIdHex: String?,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val receivedOrSavedAtMs: Long,
    val deliveryStatus: DeliveryStatus,
    val transportsUsed: Set<TransportId>,   // Used by UI to display internet / BLE icon per message
    val isRequest: Boolean,                 // True while sender is UNKNOWN_REQUEST
)

data class StoredWireFragment(
    val msgId: ByteArray,                   // 16 bytes
    val fragIndex: Int,                     // 0 until fragTotal
    val fragTotal: Int,
    val frameBytes: ByteArray,              // Complete serialized OmniMesh wire frame
)

data class QueueEntry(
    val msgId: ByteArray,                   // 16 bytes, primary key
    val msgType: Int,                       // 0x01 DIRECT_MESSAGE or 0x02 DELIVERY_RECEIPT
    val recipientX25519Pk: ByteArray?,      // Non-null for own messages (needed for Nostr mailbox tag); null for opaque relayed frames
    val isRelayedThirdParty: Boolean,       // True iff opaque frame received from another node for forwarding
    val sourcePeerHint: String?,            // Ephemeral peer handle to avoid echo-back (not relied on across restart)
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val relayExpirySec: Long,
    val attemptCount: Int,
    val nextRetryAtMs: Long,
    val status: DeliveryStatus,
)

data class PartialAssemblyMeta(
    val msgId: ByteArray,
    val version: Int,
    val msgType: Int,
    val immutableFlags: Int,
    val fragTotal: Int,
    val totalEncryptedLen: Int,
    val relayExpirySec: Long,
    val sourceNeighborKey: String,          // Ephemeral neighbor key for 8-incomplete/neighbor limit
    val firstSeenWallMs: Long,
    val timeoutAtWallMs: Long,              // firstSeenWallMs + 600_000 (10 min)
    val receivedBitmap: Int,                // Bit i set iff frag_index == i is persisted
)

sealed interface SeenLookupResult {
    data object New : SeenLookupResult
    data object Duplicate : SeenLookupResult
    data object Conflict : SeenLookupResult // Same (msg_id, frag_index), different content_digest!
}

data class StoredContact(
    val ed25519Pk: ByteArray,               // 32 bytes, primary key
    val x25519Pk: ByteArray,                // 32 bytes
    val keyId: ByteArray,                   // 8 bytes
    val displayName: String,
    val trustState: ContactTrustState,
    val fingerprint: String,                // Formatted 6x5 uppercase hex fingerprint
    val addedAtMs: Long,
    val verifiedAtMs: Long?,
    val previousKeyId: ByteArray?,          // Populated if KEY_CHANGED occurred
)

data class AppSettings(
    val internetMode: InternetMode = InternetMode.OFF,
    val internetDisclosureAccepted: Boolean = false,
    val bridgeOptInAccepted: Boolean = false,
    val nostrRelayUrls: List<String> = emptyList(),
)
```

### 2.2 `MessageStore`

```kotlin
interface MessageStore {
    /** Observe all non-request messages for a peer, ordered by createdAtMs ascending. */
    fun observeConversation(peerEd25519Pk: ByteArray): Flow<List<StoredMessage>>

    /** Observe all conversations' latest message summary for the chat list. */
    fun observeConversationsSummary(): Flow<List<StoredMessage>>

    /** Observe isolated messages from UNKNOWN_REQUEST senders. */
    fun observeMessageRequests(): Flow<List<StoredMessage>>

    suspend fun getMessage(msgId: ByteArray): StoredMessage?

    /** True if msgId was previously verified and delivered (blocks late fragments). */
    suspend fun hasDeliveredMarker(msgId: ByteArray): Boolean

    /**
     * Atomically:
     * 1. Insert the verified inbound message (ignored if msgId already delivered),
     * 2. Persist DeliveredMarker(msgId, expiresAtMs),
     * 3. Delete all partial reassembly rows for msgId.
     * Returns true iff this call transitioned msgId from undelivered -> delivered (guarantees single delivery).
     */
    suspend fun commitVerifiedInboundMessage(message: StoredMessage): Boolean

    /**
     * Atomically record a verified DELIVERY_RECEIPT for an outbound message:
     * 1. Persist DeliveredMarker(receiptMsgId, receiptExpiresAtMs),
     * 2. Delete partial reassembly rows for receiptMsgId,
     * 3. Monotonically advance original outbound message `ackedMsgId` to DELIVERED_CONFIRMED
     *    (only if original message exists and was addressed to `receiptSenderEd25519Pk`).
     * Returns true iff an outbound message transitioned to DELIVERED_CONFIRMED.
     */
    suspend fun commitVerifiedReceipt(
        receiptMsgId: ByteArray,
        receiptExpiresAtMs: Long,
        ackedMsgId: ByteArray,
        receiptSenderEd25519Pk: ByteArray,
        deliveredAtMs: Long,
        viaTransport: TransportId,
    ): Boolean

    /** Monotonically update outbound status / record transport used (never downgrades DELIVERED_CONFIRMED). */
    suspend fun recordOutboundTransportSend(
        msgId: ByteArray,
        transport: TransportId,
    )

    /** Mark non-confirmed expired outbound messages as EXPIRED. */
    suspend fun markExpired(msgId: ByteArray)

    // --- Persisted Partial Reassembly (survives app restarts) ---

    suspend fun countActivePartialsForNeighbor(sourceNeighborKey: String): Int
    suspend fun countTotalActivePartials(): Int
    suspend fun getPartialMeta(msgId: ByteArray): PartialAssemblyMeta?

    /**
     * Persist one fragment of an incomplete message.
     * Enforces header-invariant consistency across fragments of msgId; returns updated PartialAssemblyMeta,
     * or null if the fragment conflicts with stored header invariants (caller flags CONFLICTING_FRAGMENT).
     */
    suspend fun upsertPartialFragment(
        meta: PartialAssemblyMeta,
        fragIndex: Int,
        fragPayload: ByteArray,
    ): PartialAssemblyMeta?

    /** Retrieve all fragments ordered 0..fragTotal-1 once bitmap is complete. */
    suspend fun getAllPartialFragments(msgId: ByteArray): List<ByteArray>

    /** Evict a single partial assembly (e.g., on AEAD decryption failure or completion). */
    suspend fun deletePartial(msgId: ByteArray)

    /** Prune expired partial assemblies (timeout > 10 min or relay_expiry_sec passed) and oldest if > 64. */
    suspend fun pruneExpiredPartials(nowWallMs: Long): Int

    /** Prune DeliveredMarkers past expiresAtMs + CLOCK_SKEW_GRACE_MS. */
    suspend fun pruneExpiredDeliveredMarkers(nowWallMs: Long): Int
}
```

### 2.3 `QueueStore`

```kotlin
interface QueueStore {
    /**
     * SAVE-BEFORE-SEND ATOMIC TRANSACTION:
     * Persists the outbound StoredMessage (for DIRECT_MESSAGE; null for RECEIPT),
     * the QueueEntry (status = QUEUED), and all canonical wire fragments in one ACID transaction.
     */
    suspend fun enqueueOutboundAtomic(
        chatMessage: StoredMessage?,
        entry: QueueEntry,
        fragments: List<StoredWireFragment>,
    )

    /**
     * Enqueue a single opaque third-party relayed frame (bounded to max 512 active relay frames;
     * drops oldest lowest-priority relay entry if at cap).
     */
    suspend fun enqueueRelayFrame(
        entry: QueueEntry,
        fragment: StoredWireFragment,
    ): Boolean

    /** Load all due non-expired entries (`nextRetryAtMs <= nowWallMs` and status in QUEUED/SENT_UNCONFIRMED). */
    suspend fun listDueEntries(nowWallMs: Long, limit: Int = 64): List<QueueEntry>

    /** Load pre-built immutable wire fragments for an entry. */
    suspend fun getFragments(msgId: ByteArray): List<StoredWireFragment>

    /** Update attempt counter and next jittered retry timestamp after a send attempt. */
    suspend fun recordRetryScheduled(
        msgId: ByteArray,
        attemptCount: Int,
        nextRetryAtMs: Long,
        sentOnAnyTransport: Boolean,
    )

    /**
     * Reset backoff timer for pending entries when a new peer connects or a transport becomes available.
     * Throttled by router (>= 2 s between resets).
     */
    suspend fun triggerImmediateRetryForPending(nowWallMs: Long)

    /** Remove queue entry and its pending fragments once DELIVERED_CONFIRMED or EXPIRED. */
    suspend fun completeAndRemove(msgId: ByteArray)

    /**
     * Restart recovery:
     * 1. Remove expired entries (returning their msgIds so MessageStore can mark non-confirmed ones EXPIRED),
     * 2. Reset stale in-flight state and schedule immediate retry for surviving entries.
     */
    suspend fun recoverAfterRestart(nowWallMs: Long): List<ByteArray>

    /** Observe count of pending own outbound messages (for UI status indicators). */
    fun observePendingOwnCount(): Flow<Int>
}
```

### 2.4 `SeenCache`

```kotlin
interface SeenCache {
    /**
     * Atomically check and record `(msgId, fragIndex) -> contentDigest16B`.
     * - If absent: insert with `expiresAtWallMs` (evicting expired / oldest entries to stay <= 10,000), return New.
     * - If present and stored digest == contentDigest16B: return Duplicate.
     * - If present and stored digest != contentDigest16B: do NOT overwrite; return Conflict.
     */
    suspend fun checkAndRecord(
        msgId: ByteArray,
        fragIndex: Int,
        contentDigest16B: ByteArray,
        nowWallMs: Long,
        expiresAtWallMs: Long,
    ): SeenLookupResult

    /** Remove expired entries and enforce SEEN_CACHE_MAX_ENTRIES (10,000) hard cap. */
    suspend fun pruneExpired(nowWallMs: Long): Int

    suspend fun size(): Int
}
```

### 2.5 `ContactStore` and `SettingsStore`

```kotlin
interface ContactStore {
    fun observeContacts(): Flow<List<StoredContact>>
    fun observeRequests(): Flow<List<StoredContact>>
    suspend fun getByEd25519Pk(ed25519Pk: ByteArray): StoredContact?
    suspend fun getByKeyId(keyId: ByteArray): StoredContact?

    /**
     * Upsert contact from QR/copy-paste card.
     * If a contact already exists with the same identity or alias under a different key,
     * preserves key-change warning semantics and never auto-sets VERIFIED.
     */
    suspend fun upsertContact(contact: StoredContact)

    /** Transition UNVERIFIED / KEY_CHANGED -> VERIFIED after fingerprint confirmation. */
    suspend fun markVerified(ed25519Pk: ByteArray, verifiedAtMs: Long)

    /** Transition known contact to KEY_CHANGED (clears VERIFIED, stores previousKeyId). */
    suspend fun markKeyChanged(
        ed25519Pk: ByteArray,
        newX25519Pk: ByteArray,
        newKeyId: ByteArray,
    )

    /** Accept an UNKNOWN_REQUEST sender into UNVERIFIED contacts and clear isRequest on their messages. */
    suspend fun acceptRequest(ed25519Pk: ByteArray, displayName: String)

    /** Block or unblock a sender. Blocked senders' inbound frames are silently dropped with no receipt. */
    suspend fun setBlocked(ed25519Pk: ByteArray, blocked: Boolean)
}

interface SettingsStore {
    fun observeSettings(): Flow<AppSettings>
    suspend fun getSettings(): AppSettings
    suspend fun updateInternetMode(mode: InternetMode)
    suspend fun markInternetDisclosureAccepted()
    suspend fun markBridgeOptInAccepted()
    suspend fun updateNostrRelays(relayUrls: List<String>)
}
```

---

## 3. `KeyStore` Contract (`core/crypto`)

### 3.1 Pure-Kotlin Interface

```kotlin
package com.omnimesh.core.crypto

data class PublicIdentity(
    val ed25519PublicKey: ByteArray,  // 32 bytes
    val x25519PublicKey: ByteArray,   // 32 bytes
    val keyId: ByteArray,             // 8 bytes
)

data class DecryptionKeyDescriptor(
    val keyId: ByteArray,             // 8 bytes
    val x25519PublicKey: ByteArray,   // 32 bytes
    val isPrimary: Boolean,           // True for active key; false for Phase 8 grace-period rotated keys
)

interface KeyStore {
    /**
     * Returns the device's active public identity, generating and persisting a new
     * Keystore-wrapped Ed25519 + X25519 identity atomically if none exists yet.
     */
    suspend fun getOrCreateIdentity(): PublicIdentity

    /** Returns true if an active wrapped identity and wrapping key exist. */
    suspend fun hasIdentity(): Boolean

    /**
     * Returns all local decryption key descriptors (1 key in Phase 1; supports Phase 8 rotation).
     * Used by receiver key selection to match `recipient_tag` before calling X25519.
     */
    suspend fun listDecryptionKeys(): List<DecryptionKeyDescriptor>

    /**
     * Sign the 194-byte canonical_signed_bytes with the active Ed25519 private key.
     * Private key bytes are unwrapped on demand (or held in a wipeable buffer) and zeroized on wipe.
     */
    suspend fun signCanonicalBytes(canonicalBytes: ByteArray): ByteArray // 64-byte Ed25519 signature

    /**
     * Perform X25519 scalar multiplication with the private key matching `keyId` and `ephemeralPublicKey`.
     * Returns 32-byte shared secret (caller MUST zeroize after HKDF) or null if keyId unknown / low-order point.
     */
    suspend fun computeX25519SharedSecret(
        keyId: ByteArray,
        ephemeralPublicKey: ByteArray,
    ): ByteArray?

    /**
     * Unwrap (or generate and wrap on first run) the random 32-byte SQLCipher database key.
     * Caller MUST zeroize the returned ByteArray immediately after opening Room/SQLCipher.
     */
    suspend fun getOrCreateDatabaseKey(): ByteArray

    /**
     * KEY-FIRST PANIC WIPE STEP:
     * 1. Deletes the Android Keystore hardware-backed AES wrapping key alias FIRST.
     * 2. Zeroizes all in-memory secret key buffers.
     * 3. Deletes wrapped key files (`db_key.wrap`, `identity_keys.wrap`).
     * MUST succeed idempotently even if called when keys are already missing.
     */
    suspend fun destroyAllKeys()
}
```

### 3.2 Android Key Wrapping Architecture (`app-android/`)

1. **Master Wrapping Key (Android Keystore):**
   - Provider: `"AndroidKeyStore"`
   - Alias: `"omnimesh.master.wrap.v1"`
   - Algorithm: `AES`, Key size: `256` bits, Mode: `GCM`, Padding: `NoPadding` (`AES/GCM/NoPadding`), Tag length: `128` bits.
   - `KeyGenParameterSpec`:
     - `PURPOSE_ENCRYPT or PURPOSE_DECRYPT`
     - `setRandomizedEncryptionRequired(true)` (fresh 12-byte IV generated by Android Keystore on every wrap)
     - `setUserAuthenticationRequired(false)` (required so the connected-device foreground service can relay/receive while screen is locked)
     - `setIsStrongBoxBacked(true)` on API 28+ with graceful catch of `StrongBoxUnavailableException` falling back to TEE-backed Android Keystore!
   - **Never** use deprecated `androidx.security:security-crypto` (`MasterKey` / `EncryptedSharedPreferences`).
2. **Wrapped Key Blob Format** (stored in `context.noBackupFilesDir/keys/` with mode `0600`, written atomically via temp file + fsync + rename):
   ```text
   Offset  0      (1 byte) : blob_version = 0x01
   Offset  1..12  (12 bytes): gcm_iv (12-byte random IV returned by Cipher.getIV())
   Offset 13..end (N + 16 B): AES-256-GCM ciphertext + 16-byte authentication tag
   AAD for AES-GCM          : ASCII blob purpose string ("omnimesh.wrap.dbkey.v1" or "omnimesh.wrap.identity.v1")
   ```
   Binding the blob purpose in AES-GCM AAD prevents file-swap attacks between `db_key.wrap` and `identity_keys.wrap`.
3. **Android Backup Exclusion (Mandatory):**
   - `AndroidManifest.xml`: `android:allowBackup="false"`, `android:fullBackupContent="false"`, and `android:dataExtractionRules="@xml/data_extraction_rules"` excluding all `<cloud-backup>` and `<device-transfer>` domains (`root`, `file`, `database`, `sharedpref`, `external`).
   - Wrapped blobs live in `noBackupFilesDir/keys/`.

---

## 4. Panic Wipe — Exact Key-First Sequence & Inaccessibility Inventory

### 4.1 What Becomes Cryptographically Inaccessible Immediately on Key Destruction
The moment `AndroidKeyStore.deleteEntry("omnimesh.master.wrap.v1")` completes (Step 2 below), the non-exportable hardware AES-256-GCM master key is permanently destroyed. Even before any file is unlinked from flash storage, **ALL** of the following become permanently unreadable:
1. `noBackupFilesDir/keys/identity_keys.wrap` — Device Ed25519 signing key and X25519 decryption key.
2. `noBackupFilesDir/keys/db_key.wrap` — 32-byte random SQLCipher database key.
3. `databases/omnimesh.db`, `omnimesh.db-wal`, `omnimesh.db-shm` — All SQLCipher-encrypted tables:
   - Full chat history and Message Requests (`MessageStore`)
   - All pending outbound messages and encrypted fragments (`QueueStore`)
   - All partial inbound reassembly fragments (`MessageStore`)
   - All contacts, display names, trust/verification states, and blocklists (`ContactStore`)
   - All `SeenCache` history (`SeenCache`)
   - All persisted settings and custom Nostr relay URLs (`SettingsStore`)

### 4.2 Ordered Panic Wipe Algorithm (`PanicWipeCoordinator`)
Triggered only after the user's triple-tap on the app logo + completion of the cancellable 3-second countdown (UI owned by Person B):
1. **Step 1 — Halt Transports & Background Work:** Stop `NostrTransport` (closing sockets/subscriptions immediately), stop `BleTransport`, and cancel all router/retry coroutines.
2. **Step 2 — Key-First Cryptographic Destruction (BEFORE file deletion!):**
   - Write a small empty marker `noBackupFilesDir/.wipe_in_progress` (crash-recovery sentinel).
   - Call `KeyStore.destroyAllKeys()`:
     - Execute `androidKeyStore.deleteEntry("omnimesh.master.wrap.v1")`.
     - Verify `!androidKeyStore.containsAlias("omnimesh.master.wrap.v1")`.
     - Zeroize every in-memory key buffer (`ed25519Sk`, `x25519Sk`, cached `dbKey`).
3. **Step 3 — Database Close & File Removal:**
   - Close the Room/SQLCipher `AppDatabase` instance.
   - Delete `omnimesh.db`, `omnimesh.db-wal`, `omnimesh.db-shm`, `noBackupFilesDir/keys/*`, `cacheDir/*`, and any app preferences/DataStore files.
   - Remove `.wipe_in_progress` sentinel.
4. **Step 4 — Crash-Safe Recovery:**
   - If the phone loses power between Step 2 and Step 3, on next launch startup detects either `.wipe_in_progress` OR (`omnimesh.db` exists AND `!androidKeyStore.containsAlias("omnimesh.master.wrap.v1")`), deletes all remaining orphaned files cleanly, and initializes a fresh blank state without crashing on a `BadPaddingException` / `SQLiteDatabaseCorruptException`.

---

## 5. Verified Library Compatibility Report (A0.2 Pre-Freeze Verification)

Per **A0.2** (*"Verify the chosen libraries support the intended Android integration before freezing it"*), the following library choices were verified against `minSdk = 26`, target Android 15+/16 KB memory page alignment, KMP-readiness, and active security maintenance (verified Nov 2026):

| Component | Recommended Dependency | Verified Version | `minSdk` | 16 KB ELF Page Aligned? | Notes & Verification Findings |
| --- | --- | --- | --- | --- | --- |
| **SQLCipher (Android)** | `net.zetetic:sqlcipher-android` + `androidx.sqlite:sqlite` | `4.20.0@aar` | API 23 (`<= 26`) | **Yes** (since `4.6.1`) | Replaces deprecated `net.zetetic:android-database-sqlcipher`. Call `System.loadLibrary("sqlcipher")`. Supports Room 2 (`SupportOpenHelperFactory`) and Room 3 (`SQLCipherDriver`). |
| **Room (Android)** | `androidx.room:room-runtime`, `room-ktx`, `room-compiler` (KSP) | `2.8.5` *(or Room 3 `3.0.3`)* | API 21 (`<= 26`) | Pure Java/Kotlin | Recommend **Room `2.8.5` + KSP + `SupportOpenHelperFactory`** for Phase 1 maturity and Robolectric/AndroidX test stability. Coordinate final choice with B0.2 Gradle version catalog. |
| **Android Keystore Wrapping** | Platform `java.security.KeyStore` (`AndroidKeyStore`) + `javax.crypto.Cipher` (`AES/GCM/NoPadding`) | Android SDK 26+ | API 23 (`<= 26`) | Platform API | **`androidx.security:security-crypto` (`EncryptedSharedPreferences`/`MasterKey`) is officially deprecated by Google** — DO NOT USE. Use direct `AndroidKeyStore` AES-256-GCM wrapping + StrongBox fallback. |
| **libsodium (Android + JVM)** | Android: `com.goterl:lazysodium-android:5.2.0` + `net.java.dev.jna:jna:5.14.0@aar`<br>JVM tests: `com.goterl:lazysodium-java:5.2.0` | `5.2.0` (libsodium `1.0.20`) | API 24 (`<= 26`) | **Yes** (since `5.2.0`) | Isolated behind pure-Kotlin `CryptoBackend` interface in `core/crypto` so `core/` never imports JNA/Android. Supports `crypto_sign_ed25519_detached`, `crypto_scalarmult`, `crypto_auth_hmacsha256`, `crypto_aead_xchacha20poly1305_ietf`. Phase 3 iOS can swap in `ionspin` KMP or Swift `swift-sodium`/`CryptoKit` verified via golden vectors. |
| **LZ4 Compression** | `at.yawk.lz4:lz4-java` | `1.14.1` | Java 8 / API 26 | Pure Java safe path | **CRITICAL FINDING:** Original `org.lz4:lz4-java` is discontinued and has **CVE-2025-12183** (OOB read in unsafe/fast decompressors). MUST use community fork `at.yawk.lz4:lz4-java:1.14.1` AND strictly call `LZ4Factory.safeInstance().safeDecompressor()`. |
| **Protobuf (KMP-ready)** | `com.squareup.wire` (`wire-runtime` + Wire Gradle plugin) | `5.x / 6.x` stable | Java 8 / KMP | Pure Kotlin | Clean KMP-compatible generated Kotlin models (`encodeInTagOrder` enabled), zero Android dependencies inside `core/`. |
| **Nostr BIP-340 Schnorr** | `fr.acinq.secp256k1:secp256k1-kmp` (with `-jni-android` & `-jni-jvm`) | Latest stable | API 21+ / KMP | Verify JNI `.so` via APK Analyzer in B0.2/A1.4 | Standard KMP binding to `libsecp256k1` for BIP-340 throwaway event signing. Confirm 16 KB alignment in APK Analyzer during **A1.4** (or use `com.vitorpamplona.schnorr256k1:schnorr256k1-kmp`). |

---

## 6. Open Items for AB0.1 Joint Review with Person B

1. **Room 2 (`2.8.5` + `SupportOpenHelperFactory`) vs. Room 3 (`3.0.3` + `SQLCipherDriver`):** Align with Person B's **B0.2** Gradle version catalog and Android Gradle Plugin version.
2. **`MessagingService` Wiring Boundary:** Confirm how Person B's **B0.2** `MessagingService` contract invokes `PanicWipeCoordinator` and observes `MessageStore` / `ContactStore` / `SettingsStore` flows.
3. **Robolectric & Instrumented Test Strategy for SQLCipher + Android Keystore:** Note that `AndroidKeyStore` and native `libsqlcipher.so` require Android instrumented tests (emulator/real phone) in addition to pure JVM unit tests on the in-memory stores. Confirm CI emulator or device-verification plan in **B0.2 / AB0.1**.
