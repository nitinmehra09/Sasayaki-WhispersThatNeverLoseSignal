# Phase 1 — Person B Security & Integration Cross-Review (`AB1.1`)

- **Reviewer:** Person B (Android and radio)
- **Reviewed Commit:** Person A's `person-a/independent-phases-1-to-8` (`4a98964`) merged onto integration branch `person-b/integration-wiring`
- **Scope (`docs/build-plan.md` `AB1.1`):**
  1. Crypto & wire-envelope composition (`:core`)
  2. Key wrapping, Room/SQLCipher persistence & key-first panic wipe (`:app-android` `com.omnimesh.app.data.*`)
  3. Internet consent, Nostr throwaway keys & immediate shutdown (`:transports:internet-nostr`, `:core`)
  4. Shared `TransportConformanceSuite` verification across Fake, BLE, and Nostr

---

## 1. Summary Verdict

Person A's `4a98964` implementation is clean, modular, strictly preserves `:core` JVM purity, passes all golden vectors (`GV-01`..`GV-06` and `NEG-01`..`NEG-10`) against real libsodium, enforces key-first panic wipe ordering, and enforces Nostr throwaway per-event keys + `OFF` zero-I/O.

During integration wiring (`person-b/integration-wiring`), Person B identified **1 real integration blocker** (fixed on `person-b/integration-wiring` with a 3-node Room+BLE regression test for Person A's review) and **3 non-blocking hardening/alignment items** for Person A to own before `AB1.1` / `AB1.2` sign-off.

---

## 2. Findings & Action Items

### Finding 1 (HIGH — Integration Blocker, Fixed on `person-b/integration-wiring`): `RoomQueueStore` dropped all relayed third-party frames
- **Location:** `app-android/src/main/kotlin/com/omnimesh/app/data/store/RoomStores.kt` (`enqueueRelayFrame`, `QueueEntryEntity.toModel()`)
- **Issue:** `enqueueRelayFrame` persisted relayed queue entries and fragments under composite primary key `entryKeyHex = "${entry.msgId.toHexLower()}-${fragment.fragIndex}"`, whereas `QueueEntryEntity.toModel()` returned `QueueEntry(msgId = Bytes.fromHex(msgIdHex), ...)` (16 bytes without the fragment suffix). When `MeshRouter.processDueQueue()` subsequently called `queueStore.getFragments(entry.msgId)` and `queueStore.completeAndRemove(entry.msgId)`, `QueueDao` queried `WHERE entry_key_hex = :msgIdHex`, returning **0 fragments** and deleting **0 rows** — causing every third-party relayed frame to fail forwarding and remain stuck until expiry when backed by Room. (`InMemoryQueueStore` avoided this by storing a 17-byte `msgId + fragIndex` key in `entry.msgId`.)
- **Fix applied on `person-b/integration-wiring` for A's review:** Aligned `RoomQueueStore.enqueueRelayFrame` to use the exact 17-byte hex key (`entry.msgId.toHexLower() + "%02x".format(fragment.fragIndex)`) and `QueueEntryEntity.toModel()` to return `Bytes.fromHex(entryKeyHex)`, matching `InMemoryQueueStore` with zero Room schema changes. Verified end-to-end by `RealAppIntegrationTest` 3-node `A -> B(Room) -> C` offline BLE relay + signed delivery receipt!

### Finding 2 (MEDIUM — Thread Safety, **RESOLVED on `integration/final-unified-build`**): `NostrTransport.config` read from OkHttp callback threads without `@Volatile`
- **Location:** `transports/internet-nostr/src/main/kotlin/com/omnimesh/transport/nostr/NostrTransport.kt` (`private var config`, read inside `RelayListener.onOpen` / `onMessage`)
- **Issue:** `configure()` updates `config` inside `mutex.withLock`, but OkHttp invokes `RelayListener.onOpen` and `onMessage` on OkHttp dispatcher threads without acquiring `mutex`. Without `@Volatile` (or an `AtomicReference`), memory visibility of `config.mode == InternetMode.OFF` across threads is not formally guaranteed by the JMM during an immediate shutdown race.
- **Resolution:** Annotated `config` and `profile` with `@Volatile` and added a generation-guarded `RelayListener` (`AtomicLong`) so stale OkHttp callbacks from a stopped socket cannot corrupt a restarted transport. Verified by `NostrTransportConformanceTest`.

### Finding 3 (MEDIUM — Persistence Alignment, **RESOLVED on `integration/final-unified-build`**): `CoreMessagingService` keeps `displayName`, `unreadCounts`, and `pendingOutboundCount` in-memory only
- **Location:** `core/src/main/kotlin/com/omnimesh/core/service/CoreMessagingService.kt`, `core/src/main/kotlin/com/omnimesh/core/store/`, `app-android/src/main/kotlin/com/omnimesh/app/data/`
- **Issue:** Consistent with `docs/phase-0-b-review-notes.md` §1.3 (which A's `4a98964` predates):
  1. `setDisplayName(...)` updated an in-memory field that reset to `"OmniMesh User"` after process restart.
  2. `unreadCounts` was an in-memory `MutableStateFlow` not persisted in `MessageStore` (`isRead` / `markConversationRead`).
  3. `ConversationSummary.pendingOutboundCount` was hardcoded to `0`.
- **Resolution:** Added `localDisplayName` to `AppSettings` / `AppSettingsEntity` / `SettingsStore.updateDisplayName`, added `isRead` to `StoredMessage` / `MessageEntity` plus `markConversationRead`, `observeUnreadCounts`, and `observePendingCountsByPeer` to `MessageStore` / `InMemoryMessageStore` / `RoomMessageStore`, and wired `CoreMessagingService` to restore `localDisplayName` on `start()` and combine live persisted unread + pending counts into `conversations`. Verified across DB close/reopen in `AndroidPersistenceAndWipeTest`.

### Finding 4 (LOW — Lifecycle Note, Handled in Person B's `AndroidOmniMeshService`): Post-wipe `"Start Fresh"` requires re-opening a fresh Room database
- **Location:** `core/src/main/kotlin/com/omnimesh/core/service/CoreMessagingService.kt` (`requestPanicWipe` -> `start`) + `app-android/src/main/kotlin/com/omnimesh/app/OmniMeshAppContainer.kt`
- **Observation:** Because `AndroidPanicWipeCoordinator` closes and deletes `omnimesh.db`, calling `start()` on the same `CoreMessagingService` instance holding closed `Room*Store(db)` wrappers would fail on the closed SQLite pool.
- **Resolution:** Person B's `AndroidOmniMeshService` wraps `CoreMessagingService` + `AndroidPanicWipeCoordinator`, runs `recoverInterruptedWipeIfNeeded()` on startup BEFORE `OmniMeshDatabase.openEncrypted()`, invokes `AndroidPanicWipeCoordinator.executePanicWipe()` directly on panic wipe, and cleanly opens a brand-new database + fresh identity on post-wipe `start()`. Verified in `RealAppIntegrationTest`.

---

## 3. Area-by-Area Cross-Review Checklist (`AB1.1`)

### 3.1 Crypto & Envelope Composition (`:core`, `LazySodiumAndroidBackend`)
- [x] **No homebrew primitives:** `LazySodiumAndroidBackend` and `LazySodiumJvmBackend` delegate Ed25519, X25519, and XChaCha20-Poly1305 directly to libsodium (`crypto_sign_*`, `crypto_scalarmult`, `crypto_aead_xchacha20poly1305_ietf_*`).
- [x] **Sender identity & signature hidden inside ciphertext:** Verified in `EnvelopeProcessor.sealInternal` — `senderEd25519Pk`, `senderX25519Pk`, `senderKeyId`, and Ed25519 `signature` live inside `InnerMessageData` encrypted with ephemeral X25519 + XChaCha20-Poly1305; only opaque `recipient_tag`, `eph_x25519_pk`, and outer 32-byte header appear on the wire.
- [x] **Zeroization of transient secrets:** `ephSk`, `sharedSecret`, `DerivedAeadMaterial` (`prk`, `aeadKey`, `aeadNonce`), and `packed.containerBytes` are zeroized in `finally` blocks during seal/open; `rawKey` in `OmniMeshDatabase.openEncrypted` and `throwawaySk`/`auxRand` in `NostrEventCodec.wrapAndSignFrame` are zeroized in `finally`.
- [x] **Safe LZ4 decompression (CVE-2025-12183):** `PlaintextContainerCodec` uses `at.yawk.lz4:lz4-java:1.14.1` strictly via `LZ4Factory.safeInstance().safeDecompressor()`, enforcing `MAX_LZ4_RATIO = 16`, `dataLen < uncompressedLen`, non-zero zero-padding check, and exact `produced == uncompressedLen`.
- [x] **Anti-oracle delivery receipts (`T-13`):** `MeshRouter.processVerifiedChat` never sends automatic delivery receipts to unknown (`UNKNOWN_REQUEST`) or `BLOCKED` senders.
- [x] **Golden vectors:** `python docs/vectors/verify_vectors.py` and `:core:test` (`GoldenVectorsAndCoreTest`, `GV-01`..`GV-06`, `NEG-01`..`NEG-10`) pass.

### 3.2 Key Wrapping, Persistence & Key-First Panic Wipe
- [x] **Direct `AndroidKeyStore` AES-256-GCM:** `HardwareAndroidKeyStoreCipher` avoids deprecated `androidx.security:security-crypto`, attempts StrongBox on API 28+, and falls back cleanly to TEE-backed Keystore on `StrongBoxUnavailableException`.
- [x] **Key-first wipe order:** `AndroidPanicWipeCoordinator.executePanicWipe()` writes `.wipe_in_progress`, deletes the Android Keystore master wrapping key **BEFORE** closing Room and deleting `omnimesh.db` / `-wal` / `-shm` / `keys/` / `cache/`, and clears the sentinel. Verified via `AndroidPersistenceAndWipeTest` and `RealAppIntegrationTest`.
- [x] **Crash recovery on startup:** `AndroidOmniMeshService` invokes `recoverInterruptedWipeIfNeeded()` BEFORE calling `OmniMeshDatabase.openEncrypted()`.
- [x] **Backups disabled:** `android:allowBackup="false"` verified in `MainActivityRobolectricTest`, wrapped keys stored under `noBackupFilesDir/keys/`.

### 3.3 Internet Consent, Nostr & Shutdown
- [x] **`OFF` means zero I/O:** Verified in `NostrTransportConformanceTest` (`TC-11`, `totalConnectionAttempts == 0`), `CoreMessagingService` (`start()` skips internet transports when `OFF`), and `RealAppIntegrationTest`.
- [x] **Fresh throwaway keys per event:** `NostrEventCodec.wrapAndSignFrame` generates a new secp256k1 keypair per published event, signs BIP-340 Schnorr over NIP-01 canonical ID, attaches NIP-40 `expiration` + backward jitter (`0..300 s`), and zeroizes the throwaway secret in `finally`.
- [x] **Disclosure enforcement:** `CoreMessagingService.setInternetMode` blocks `OWN_MESSAGES` until `INTERNET_FIRST_USE` is acknowledged and blocks `BRIDGE` until `BRIDGE_OPT_IN` is acknowledged.
- [x] **Satellite slow-link bridge (Phase 7):** `AndroidOmniMeshService.applySatelliteSlowLink` directly toggles `NostrTransport.setLinkProfile(SATELLITE_SLOW_LINK | STANDARD)` (`256 B` cap & bridging disabled on slow links).

### 3.4 Shared Transport Conformance (`TC-01`..`TC-10`)
- [x] **Fake (`:simulator`):** Passes `TransportConformanceSuite.runAllCommonChecks` (`SimulatorScenariosTest`).
- [x] **BLE (`:transports:ble-mesh`):** Passes `TransportConformanceSuite.runAllCommonChecks` (`BleSharedTransportConformanceTest`, MTU 247 link-fragmentation path) + `BleRawFrameConformanceTest`.
- [x] **Nostr (`:transports:internet-nostr`):** Passes `TransportConformanceSuite.runAllCommonChecks` + `TC-11` (`NostrTransportConformanceTest`).

---

## 4. Remaining Hardware & Joint Sign-Off Items (Not Complete Until Verified)
1. ~~**Person A review & sign-off** on Finding 1 (`RoomStores.kt` relay fix) + fixes for Findings 2–3 (`@Volatile` on `NostrTransport.config`, persistent `localDisplayName`/`isRead`/`pendingOutboundCount`).~~ **RESOLVED & VERIFIED** on `integration/final-unified-build` (all 12 Gradle modules, 88/88 tests passing, debug + R8 release APKs built).
2. **Physical 2–3 phone testing:** `B0.1` BLE spike measurements, `B1.2`/`B1.3` physical BLE + connected-device foreground service verification, StrongBox/TEE on-device Keystore + SQLCipher smoke test, and `AB1.2` 3-phone airplane-mode relay acceptance test.
3. **GitHub Actions remote CI:** Passing remote CI run on `integration/final-unified-build` PR (`--max-workers=1` added to Detekt + `verify_vectors.py` step).
