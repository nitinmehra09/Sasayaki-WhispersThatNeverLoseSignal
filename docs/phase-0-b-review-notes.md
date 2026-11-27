# Phase 0 — Person B Review Notes & Handoff (`AB0.1` / `AB0.2`)

> **Author:** Person B (Android and radio)  
> **Phase:** Phase 0 — Foundations and Specification  
> **Status:** `REVIEWED PERSON A'S 9e94ee9 — 6 alignment fixes requested before AB0.2 freeze; physical B0.1 BLE spike still pending`  
> **Reviewed Commit:** `nitinmehra09/OmniMesh` `person-a/phase-0-contracts` (`9e94ee9`, merging PR #1 `3b8aa60` + `0120e4e`)

---

## 1. Person B Review of Person A's `A0.1` / `A0.2` Contracts & `phase-0-a-review-notes.md` (`9e94ee9`)

### 1.1 Independent Verification Performed by Person B (2026-11-27)
- Reviewed `docs/protocol-spec.md`, `docs/proto/omnimesh.proto`, `docs/transport-contract.md`, `docs/storage-and-keystore-contract.md`, `docs/threat-model.md`, `docs/phase-0-a-review-notes.md`, and all `:core` Kotlin contract files (`TransportContract.kt`, `KeyStoreContract.kt`, `StorageContracts.kt`, `StorageModels.kt`, `ContractAlignmentTest.kt`).
- Independently ran `python docs/vectors/verify_vectors.py` against `9e94ee9`: **PASSED** (RFC `draft-irtf-cfrg-xchacha` A.2 & A.3.1, LZ4 block round-trip, `GV-01`..`GV-05`, and `GV-06` `NEG-01`..`NEG-10`).
- Verified `9e94ee9` builds and passes all checks locally on Person B's machine (2026-11-27, JDK 21.0.10, Android SDK 36): `ktlintCheck` PASSED, `detekt` PASSED, **20/20 tests PASSED** (`:core:test` 11/11 including `ContractAlignmentTest`, `MessagingServiceContractTest`, and `CorePurityTest`; `:app-android:testDebugUnitTest` 6/6 including Robolectric SDK 36; `:transports:ble-mesh` 1/1; `:transports:internet-nostr` 1/1; `:simulator` 1/1), and `:app-android:assembleDebug` PASSED. Both Person A and Person B have now independently verified building and running the combined project (`AB0.1`).

### 1.2 Response to Person A's 7 Answers (`docs/phase-0-a-review-notes.md` §2)
Person B **accepts all 7 freeze proposals** for `MessagingService`:
1. **ID/key hex wrappers:** Approved (`MessageId` = 32 hex chars, `ContactId` = 64 hex chars Ed25519 pubkey, `keyId` = 16 hex chars, pubkeys = 64 hex chars).
2. **Static QR / copy-paste ContactCard URI:** Approved (`omnimesh://c/v1/<Base64UrlNoPadding(ContactCard Protobuf)>`).
3. **Safety fingerprint:** Approved (120-bit `SHA-256("omnimesh.v1.fingerprint" || ed25519_pk || x25519_pk)[0..15]` as 6 groups of 5 uppercase hex chars `XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX`, normalized before constant-time comparison).
4. **Max plaintext message length:** Approved (`MAX_CHAT_TEXT_BYTES = 3,584` UTF-8 bytes).
5. **`Sent -> SentUnconfirmed` transition:** Approved (`TransportCost.isOneWay == true` OR `60_000` ms without a verified `DELIVERY_RECEIPT`).
6. **Auto-off timer ownership:** Approved (enforced inside `:core` via injectable `Clock` + persisted `autoOffAtEpochMillis` in `SettingsStore`; Android foreground service keeps process alive and wires the notification `"Turn off"` action to `disableInternetImmediately()`).
7. **Post-wipe recovery:** Approved (`requestPanicWipe()` reaches `WipeState.Completed` with `localIdentity == null`; subsequent `start()` provisions a fresh Keystore wrapping key, DB key, and identity without process crash/kill).

### 1.3 Alignment Fixes Requested from Person A Before `AB0.2` Freeze

Before dual sign-off in `AB0.2`, please resolve these 6 concrete gaps found during Person B's review of `9e94ee9`:

| # | Area | Finding | Requested Change |
| --- | --- | --- | --- |
| **1** | `StorageModels.kt` / `SettingsStore` | `AppSettings` does not store the local user's display name (`MessagingService.setDisplayName()` and `ContactCard.display_name` require persistence across restarts). | Add `localDisplayName: String` (defaulting to a safe non-blank fallback or empty until set) to `AppSettings` and `updateDisplayName(displayName: String)` to `SettingsStore`. |
| **2** | `StorageModels.kt` / `MessageStore` | `StoredMessage` has no `isRead: Boolean` field and `MessageStore` has no `markConversationRead(peerEd25519Pk: Bytes)` method needed to back `ConversationSummary.unreadCount` and `MessagingService.markConversationRead()` across restarts. | Add `isRead: Boolean` to `StoredMessage` (or equivalent persisted read cursor) and `markConversationRead(peerEd25519Pk: Bytes)` to `MessageStore`. |
| **3** | `StorageContracts.kt` (`ContactStore`) | `ContactStore` has `markKeyChanged(...)` and `markVerified(...)` (`KEY_CHANGED -> VERIFIED`), but lacks a transition for `MessagingService.acknowledgeKeyChange(contactId, acceptNewKey = true)` which accepts the changed key into `UNVERIFIED` without claiming fingerprint verification yet. | Add `acknowledgeKeyChange(ed25519Pk: Bytes)` (transitioning `KEY_CHANGED -> UNVERIFIED`) to `ContactStore`. |
| **4** | `StorageModels.kt` (`MessageTimestamps` / `StoredMessage`) | `MessagingService.DeliveryState.Sent(transport, sentAtEpochMillis)`, `SentUnconfirmed(transport, sentAtEpochMillis)`, `Delivered(transport, deliveredAtEpochMillis)`, and the 60 s `SENT -> SENT_UNCONFIRMED` timeout need persisted timestamps across restarts, but `MessageTimestamps` currently only holds `(createdAtMs, expiresAtMs, savedAtMs)`. | Add `lastSentAtMs: Long? = null` and `deliveredAtMs: Long? = null` (plus primary delivery transport if distinct from `transportsUsed`) to `MessageTimestamps` / `StoredMessage`. |
| **5** | Doc vs. Kotlin sync (`storage-and-keystore-contract.md`, `transport-contract.md`) | The compiled `:core` Kotlin files (`StorageModels.kt`, `StorageContracts.kt`, `TransportContract.kt`) are clean, but the Markdown code snippets in `docs/storage-and-keystore-contract.md` §§2.1–2.5 still show older `ByteArray`, `DeliveryStatus` (missing `SENT`), `TransportId`, and `AppSettings` (missing `autoOffAtEpochMillis`), and `docs/transport-contract.md` §2 omits `kind: TransportKind` on `TransportId`. | Sync Markdown code blocks in both docs with the compiled `:core` Kotlin files so docs and code match verbatim at `AB0.2` freeze. |
| **6** | `docs/protocol-spec.md` §7.2 (line 386) | Contains a draft editing aside (`"If next_ttl == 0? Wait — clarity check:"`) right before the normative `incoming.ttl >= 2` rule. | Clean up that paragraph to state the final `incoming.ttl >= 2` rule cleanly. |

### 1.4 Person B Decisions on Person A's Remaining `AB0.1` Open Questions

1. **BLE MTU vs. `CANONICAL_FRAG_PAYLOAD_BYTES` (`protocol-spec.md` §10 #1):**
   - Keep `448` B (`480` B max wire frame, fitting inside a single GATT write/notify when negotiated ATT MTU >= 483) as the provisional target **pending `B0.1` physical phone measurements**.
   - If older API 26–30 test phones cannot reliably negotiate MTU >= 483, we will decide after `B0.1` between BLE link-layer sub-chunking inside `:transports:ble-mesh` vs. lowering `CANONICAL_FRAG_PAYLOAD_BYTES` to `200` B (`232` B frame) and regenerating vectors before `AB0.2`.
2. **Nostr `om1-bridge` privacy/reach trade-off (`protocol-spec.md` §8.2 & §10 #2):**
   - **Person B recommends keeping the clean Phase 1 `om1-bridge` separation.** Adding a daily mailbox hint to BLE headers would break BLE per-message unlinkability (`T-01`) for passive local radio observers over a 24-hour window. Document the Phase 1 behavior clearly (`Own-Message <-> Nostr <-> Own-Message` directly; `Offline BLE <-> Bridge <-> Nostr <-> Bridge <-> Offline BLE` across bridges).
3. **Default editable seed Nostr relay list (`protocol-spec.md` §10 #3):**
   - Recommend shipping a small user-editable default seed list of 2–3 public NIP-01/NIP-40 relays (e.g., `wss://relay.damus.io`, `wss://nos.lol`, `wss://relay.primal.net`) — **never contacted while `InternetMode == OFF`** — while keeping `AppSettings(nostrRelayUrls = emptyList())` injectable/overridable for tests and local mock relays.
4. **Room `2.8.5` vs. Room 3 `3.0.3` (`storage-and-keystore-contract.md` §6 #1):**
   - **Approved: Room `2.8.5` + KSP + `SupportOpenHelperFactory`** with `net.zetetic:sqlcipher-android:4.20.0@aar`. (Note: AGP `9.2.1` built-in Kotlin requires KSP rather than KAPT.)
5. **Android Keystore + SQLCipher testing strategy (`storage-and-keystore-contract.md` §6 #3):**
   - Pure JVM + Robolectric tests run in GitHub Actions (`ubuntu-latest`) against in-memory stores.
   - Real hardware `AndroidKeyStore` + native `libsqlcipher.so` verification (`A1.3`) runs via Android instrumented tests (`connectedDebugAndroidTest`) on physical phones (with an optional CI emulator job considered in Phase 1 if needed).

---

## 2. Original Person B Inputs Incorporated by Person A (`T-17`..`T-25`)

Confirmed integrated into Person A's `9e94ee9`:
- `TransportUnavailabilityReason` added to `Transport` (`TransportContract.kt` and `docs/transport-contract.md`)
- Mandatory fixed OmniMesh Service UUID + `ScanFilter` rule for Android 8.1+ screen-off scanning (`docs/transport-contract.md` §3.5)
- Android/BLE/UI/lockscreen/backup/Internet Mode/panic-wipe threat surfaces (`T-17`..`T-25` in `docs/threat-model.md` §4)

---

## 3. Phase 0 Exit Gate (`AB0.2`) Status Matrix

> **Phase 0 remains ACTIVE.** Do NOT advance to Phase 1 until every row below is `PASSED / APPROVED`.

| Gate Criterion | Owner | Current Status |
| --- | --- | --- |
| Wire format contract + Protobuf + golden vectors | A drafted (`A0.1`), Both approve | **Reviewed by B** (`verify_vectors.py` passed on B's machine); awaiting §1.3 #6 cleanup + `B0.1` MTU confirmation |
| `Transport` contract + conformance suite spec | A drafted (`A0.1`), Both approve | **Reviewed by B**; awaiting §1.3 #5 doc sync + `B0.1` MTU confirmation |
| `MessagingService` contract | B drafted (`B0.2`), Both approve | **A reviewed & answered all 7 questions; B accepts all 7 answers** — ready to freeze alongside Storage alignment |
| Storage interfaces (`MessageStore`, `QueueStore`, `SeenCache`, `ContactStore`, `SettingsStore`) | A drafted (`A0.2`), Both approve | **Reviewed by B**; awaiting §1.3 #1–#5 fixes (`localDisplayName`, `isRead`/`markConversationRead`, `acknowledgeKeyChange`, delivery timestamps, doc sync) |
| `KeyStore` contract | A drafted (`A0.2`), Both approve | **Reviewed & approved by B** (pending final `AB0.2` sign-off with the other 4 contracts) |
| `docs/protocol-spec.md` & `docs/threat-model.md` paired and reviewed | Both (`AB0.1`) | Both drafts integrated; awaiting §1.3 fixes & `B0.1` real-phone findings |
| Physical BLE feasibility spike on 2–3 real phones (`B0.1`) | B (`B0.1`) | **Pending physical devices** (test plan & on-device probe ready) |
| Empty multi-module project builds and passes configured checks in CI | Both (`AB0.1` / `AB0.2`) | Verified locally by both A and B; remote GitHub Actions CI green run pending combined Phase 0 PR merge |
