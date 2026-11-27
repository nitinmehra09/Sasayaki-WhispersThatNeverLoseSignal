# Progress Tracker

## Current Phase and Goal

**Phase 0 — Foundations and specification (ACTIVE).** Person A owns core and data. Person B owns Android and radio. Do not start Phase 1 until all `AB0.2` exit checks pass. Start with [the role-specific checklist](../docs/build-plan.md#choose-your-role).

## Completed

- Created the six OmniMesh context documents using the project brief and the methodology ZIP's reading order.
- Recorded the team's answers to all 16 original planning questions. The [Markdown project brief](../docs/OmniMesh-Project-Doc.md) is now the source of truth in the repository.
- Replaced the proposed staffing options with the confirmed two-person split and documented ownership, dependencies, verification, and exit gates in the [build plan](../docs/build-plan.md).
- **`B0.2` (Person B — Merged on `main` via PR #1 `3b8aa60`) — App-facing contract, multi-module Android/Gradle skeleton, and CI setup:**
  - Drafted the `MessagingService` contract in [messaging-service.md](../docs/contracts/messaging-service.md) and pure-Kotlin interfaces/models in `core/src/main/kotlin/com/omnimesh/core/service/`.
  - Set up the Gradle 9.4.1 Kotlin DSL + version catalog (`gradle/libs.versions.toml`) multi-module skeleton (`:core`, `:transports:ble-mesh`, `:transports:internet-nostr`, `:simulator`, `:app-android`) with `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36` (Android 16 stable), Compose Material 3 normal + red alert theme tokens, `android:allowBackup="false"`, `ktlint`, `detekt`, JUnit 4/5, Kotest property tests, Robolectric (SDK 36), and GitHub Actions CI ([ci.yml](../.github/workflows/ci.yml)).
  - Verified locally by Person B (15/15 tests, lint, detekt, debug APK).
- **`A0.1` (Person A, branch `person-a/phase-0-contracts`) — Protocol, Protobuf, golden vectors, and `Transport` contract:**
  - Drafted [protocol-spec.md](../docs/protocol-spec.md), [omnimesh.proto](../docs/proto/omnimesh.proto), [transport-contract.md](../docs/transport-contract.md), and pure-Kotlin `Transport` / `NostrTransportControl` contracts in `core/src/main/kotlin/com/omnimesh/core/transport/TransportContract.kt` (reusing `com.omnimesh.core.service.InternetMode` & `TransportKind` and incorporating B's `TransportUnavailabilityReason`).
  - Generated and verified [phase0-golden-vectors.json](../docs/vectors/phase0-golden-vectors.json) with [verify_vectors.py](../docs/vectors/verify_vectors.py) (RFC `draft-irtf-cfrg-xchacha` A.2 & A.3.1, LZ4 block round-trip, `GV-01`..`GV-05`, and `GV-06` `NEG-01`..`NEG-10`).
- **`A0.2` (Person A, branch `person-a/phase-0-contracts`) — Storage & `KeyStore` contracts and library verification:**
  - Drafted [storage-and-keystore-contract.md](../docs/storage-and-keystore-contract.md) and pure-Kotlin interfaces/models in `core/src/main/kotlin/com/omnimesh/core/store/` (`StorageModels.kt`, `StorageContracts.kt`) and `core/src/main/kotlin/com/omnimesh/core/crypto/KeyStoreContract.kt`.
  - Verified Android library compatibility (`minSdk = 26`, 16 KB ELF alignment): `net.zetetic:sqlcipher-android:4.20.0@aar`, `androidx.room:room-runtime:2.8.5` (or Room 3 `3.0.3`), direct `AndroidKeyStore` AES-256-GCM (avoiding deprecated `androidx.security:security-crypto`), `com.goterl:lazysodium-android:5.2.0` + `lazysodium-java:5.2.0`, `at.yawk.lz4:lz4-java:1.14.1` with `safeDecompressor()` (avoiding CVE-2025-12183 on discontinued `org.lz4:lz4-java`), Square Wire, and `secp256k1-kmp`.
- **Person A local verification on Phase 0 branch `person-a/phase-0-contracts` (`9e94ee9`, pushed to `origin`):**
  - `ktlintCheck` across all 5 modules: **PASSED**
  - `detekt` across all 5 modules: **PASSED**
  - Unit, Kotest property, and Robolectric tests: **20/20 PASSED** (`:core:test` 11/11; `:app-android:testDebugUnitTest` 6/6; `:transports:ble-mesh:testDebugUnitTest` 1/1; `:transports:internet-nostr:test` 1/1; `:simulator:test` 1/1).
  - `:app-android:assembleDebug`: **PASSED** (`app-android-debug.apk` built)
  - `python docs/vectors/verify_vectors.py`: **PASSED**
- **Person A independent Phase 1–8 implementation (stacked branch `person-a/independent-phases-1-to-8`, awaiting `AB0.2` freeze, `B0.1` MTU confirmation, and `AB1.1` cross-review):**
  - **`A1.1` (`:core`):** Full pure-Kotlin crypto/protocol/routing core (`CryptoBackend` + `ProtocolCrypto`, `WireFrameCodec`, `ProtoCodec` + `ContactCardUriCodec`, `PlaintextContainerCodec` using safe `at.yawk.lz4:lz4-java:1.14.1` `safeDecompressor()`, `EnvelopeProcessor`, `InMemoryStores` + `InMemoryKeyStore`, `MeshAbuseGuard`, `MeshRouter` + `OutboundTransportDispatcher` with full multi-hop neighbor fanout and blocked/dropped non-relay isolation, and full `CoreMessagingService` implementing Person B's `MessagingService` contract with clean observer teardown and post-wipe guards). Zero `android.*` / `androidx.*` imports (`CorePurityTest` passes).
  - **`A1.2` (`:simulator`):** `LazySodiumJvmBackend`, `VirtualMeshNetwork` + `FakeTransport` (loss, latency, duplication, partition/reconnect), shared `TransportConformanceSuite` (`TC-01`..`TC-10`), and end-to-end simulation scenarios (`SimulatorScenariosTest`: `TC-01`..`TC-10`, A→B→C opaque multi-hop + signed receipt, save-before-send restart survival, BLE + internet dual-path deduplication; `MeshStressSimulationTest`: 10-node flaky mesh with 20% drop & 15% duplication delivering end-to-end with verified signed receipt + Phase 3 cost-based selector & Spray-and-Wait ranking).
  - **`A1.3` (`:app-android`, Person A `com.omnimesh.app.data.*` packages only):** `LazySodiumAndroidBackend`, `AndroidKeyStoreManager` (direct `AndroidKeyStore` AES-256-GCM wrapping, Phase 8 `rotateIdentity()` / `rotateIdentityAndSignStatement(...)` persisting grace-period retired X25519 keys across restarts) + `AndroidPanicWipeCoordinator` (strict Halt → Keystore key deletion BEFORE DB close and file cleanup, plus crash-recovery `.wipe_in_progress` marker), Room `2.8.5` + SQLCipher `4.20.0@aar` `OmniMeshDatabase` (9 entities, 5 DAOs), `RoomStores` (`RoomMessageStore`, `RoomQueueStore`, `RoomSeenCache`, `RoomContactStore`, `RoomSettingsStore`), single-entry `AndroidDataLayerFactory` (`OmniMeshAndroidDataLayer`) for Person B's `B1.3`/`B1.4` wiring, and Robolectric persistence + rotation + orphan-wipe recovery + key-first panic-wipe verification (`AndroidPersistenceAndWipeTest`).
  - **`A1.4` + Phase 7 (`:transports:internet-nostr`):** `NostrEventCodec` (lazy `secp256k1` init so `InternetMode.OFF` loads zero native crypto, `NostrLinkProfile.STANDARD` & `SATELLITE_SLOW_LINK`, NIP-01/NIP-40 expiration tag, BIP-340 throwaway per-event signing), `NostrTransport` (generation-guarded WebSocket reconnect/restart lifecycle, user-editable relays, `OWN_MESSAGES` & `BRIDGE` modes, hard `OFF` zero-I/O & immediate socket shutdown), verified against local OkHttp MockWebServer WebSocket relay for `TC-01`..`TC-11` + Phase 7 slow-link (`NostrTransportConformanceTest`).
  - **Phases 2–8 independent portable core engines, security fuzzing, & specs (`:core`, `:simulator`, `docs/`, root):**
    - Phase 2: `NfcContactPayloadCodec` (pure-Kotlin `< 1 KB` NFC NDEF RTD-URI contact payload with static QR fallback equivalence), `OmbBundleCodec` (signed `.omb` sneakernet container with USB A→Carrier→B simulator test), and `LtFountainCodec` (hardened rateless Luby Transform fountain codec for animated QR, verified recovering 2 KB payload under 35% frame loss).
    - Phase 3: `ResumableChunkTransfer` (`LargeTransferPolicy` + SHA-256 resumable chunk splitter/receiver), `SmartDtnRouter` (`CostBasedTransportSelector` + Binary Spray-and-Wait budget), `NoiseXxSession` (`Noise_XX_25519_ChaChaPoly_SHA256` handshake + transport AEAD), comprehensive security/trust/auto-off/bridge-budget & multi-codec Kotest fuzz tests (`SecurityAndFuzzingTest`), and [core-sharing-and-v1-freeze.md](../docs/core-sharing-and-v1-freeze.md) (KMP vs Swift architecture evaluation & Protocol v1 freeze checklist).
    - Phase 4 & 5: `CompactRadioProfiles` (`TinyAudioFrameCodec` for <=57 B ultrasonic/audio frames with CRC-16; `LoraNarrowLinkProfile` for 200 B MTU, 3-hop TTL clamp, regional duty cycle, plus PhoneA→BLE→LoRaGW1→200B LoRa→LoRaGW2→BLE→PhoneB simulator test).
    - Phase 6: `AmateurRadioPublicCodec` (`msg_type = 0x80` signed-only plaintext with callsign validation and hard `EncryptedPayloadForbiddenInPublicModeException` guard rejecting encrypted payloads).
    - Phase 8 & Docs: `KeyRotationManager` (dual-signed contact key rotation preserving `VERIFIED` state + persisted retired decryption keys in both `InMemoryKeyStore` and `AndroidKeyStoreManager`), [later-phases-protocol-extensions.md](../docs/later-phases-protocol-extensions.md), [crypto-review-checklist.md](../docs/crypto-review-checklist.md), and root [SECURITY.md](../SECURITY.md).
  - **Person A local verification on `person-a/independent-phases-1-to-8` (2026-11-27, JDK 21.0.6, Android SDK 36):**
    - `ktlintCheck` across all 5 modules: **PASSED**
    - `detekt` across all 5 modules: **PASSED (0 issues)**
    - Unit, Kotest property/fuzz, MockWebServer, and Robolectric tests: **53/53 PASSED (0 failures, 0 errors, 0 skipped)**:
      - `:core:test` **30/30** (`ContractAlignmentTest` 5, `GoldenVectorsAndCoreTest` 6 with real libsodium `GV-01`..`GV-06`/`NEG-01`..`NEG-10`, `Phases2To8CoreTest` 7, `SecurityAndFuzzingTest` 6, `CorePurityTest` 1, `MessagingServiceContractTest` 5)
      - `:simulator:test` **9/9** (`SimulatorModuleTest` 1, `SimulatorScenariosTest` 4, `LaterPhasesSimulationTest` 2, `MeshStressSimulationTest` 2)
      - `:transports:internet-nostr:test` **3/3** (`NostrTransportModuleTest` 1, `NostrTransportConformanceTest` 2)
      - `:transports:ble-mesh:testDebugUnitTest` **1/1**
      - `:app-android:testDebugUnitTest` **10/10** (`BleSpikeConfigTest` 5, `AndroidPersistenceAndWipeTest` 4, `MainActivityRobolectricTest` 1)
    - `:app-android:assembleDebug`: **PASSED** (`app-android-debug.apk` built)
    - `python docs/vectors/verify_vectors.py`: **PASSED**
    - *Windows note:* On Windows user profiles containing spaces (e.g., `C:\Users\Nitin Mehra`), Robolectric 4.16's native runtime URL-encodes spaces in `~/.m2` and temp paths; passing `-Duser.home=C:\Users\NITINM~1` and `-Djava.io.tmpdir=C:\Users\NITINM~1\AppData\Local\Temp` resolves it cleanly.

## In Progress / Pending Verification

- **`B0.1` (Person B — BLOCKED on physical devices):** `adb devices -l` reported `0` attached phones on 2026-11-27. Test matrix in [ble-feasibility-spike.md](../docs/ble-feasibility-spike.md) and on-device BLE probe in `app-android` (`com.omnimesh.app.spike`) are ready; physical 2–3 phone measurements across vendors/OS tiers remain pending.
- **`AB0.1` (Joint — Both review contributions prepared, awaiting B0.1 real-phone data & final pairing):**
  - Person B's review notes are in [phase-0-b-review-notes.md](../docs/phase-0-b-review-notes.md) and integrated into [threat-model.md](../docs/threat-model.md) (`T-17`..`T-25`), [transport-contract.md](../docs/transport-contract.md), and [protocol-spec.md](../docs/protocol-spec.md).
  - Person A's formal review of `MessagingService` and answers to all 7 of Person B's open questions are recorded in [phase-0-a-review-notes.md](../docs/phase-0-a-review-notes.md).
  - Both Person A and Person B have independently verified building and running the multi-module Gradle project locally.
- **`AB0.2` (Phase 0 Gate — Pending):** Requires:
  1. Person B's physical **B0.1** BLE spike results in [ble-feasibility-spike.md](../docs/ble-feasibility-spike.md).
  2. Dual approval of all five contracts (Wire format, `Transport`, `MessagingService`, Storage interfaces, `KeyStore`).
  3. Remote GitHub Actions CI green on the combined Phase 0 PR/branch.
  **Do not start Phase 1 until `AB0.2` passes.**

## Open Items (`⚠ OPEN`)

- `⚠ OPEN` (**Phase 0 / B0.1 → AB0.1 — Owner: B, then A & B**): Run the built-in BLE spike probe on 2–3 physical Android phones across tiers (API 26–30, API 31–33, API 34+) and confirm whether `CANONICAL_FRAG_PAYLOAD_BYTES` stays `448` B (`480` B frame) or drops to `200` B (`232` B frame). Regenerate golden vectors if adjusted before `AB0.2`.
- `⚠ OPEN` (**Phase 0 / AB0.1 — Owner: A & B**): Confirm Person A's 7 answers in [phase-0-a-review-notes.md](../docs/phase-0-a-review-notes.md) §2, the Nostr `om1-bridge` privacy trade-off ([protocol-spec.md](../docs/protocol-spec.md) §8.2), default seed Nostr relay list, and Room `2.8.5` vs. Room 3 `3.0.3` for Phase 1.
- `⚠ OPEN` (**Phase 0 / AB0.2 — Owner: A & B**): Confirm remote GitHub Actions CI ([ci.yml](../.github/workflows/ci.yml)) passes on the merged Phase 0 branch and record both contributors' approvals on all five contracts.

## Next Up & Handoffs

1. **Person A (manual Git step — Phase 0 PR already pushed):** `person-a/phase-0-contracts` (`9e94ee9`) is pushed to `origin` for Person B's Phase 0 PR review & CI. Person A's Phase 1–8 independent implementation is ready locally on stacked branch `person-a/independent-phases-1-to-8` (keep unmerged until `AB0.2` passes; if `B0.1` changes `CANONICAL_FRAG_PAYLOAD_BYTES`, update the single constant in `ProtocolConstants` and regenerate vectors before opening the Phase 1 PR).
2. **Person B (`B0.1` + `AB0.1` review, then `B1.1`–`B1.4`):**
   - Run the physical 2–3 phone BLE feasibility spike and fill in [ble-feasibility-spike.md](../docs/ble-feasibility-spike.md).
   - Review Person A's `A0.1` / `A0.2` contracts, `:core` interfaces, golden vectors, `threat-model.md`, and the 7 answers in [phase-0-a-review-notes.md](../docs/phase-0-a-review-notes.md).
   - After `AB0.2` passes, implement `B1.1`–`B1.4` (Android UI, BLE adapter verified against A's `TransportConformanceSuite`, foreground service, and app wiring to A's `CoreMessagingService`, `OmniMeshDatabase`, `AndroidKeyStoreManager`, `AndroidPanicWipeCoordinator`, and `NostrTransport`).
3. **Both (`AB0.1`, `AB0.2`, then `AB1.1` & `AB1.2`):** Incorporate `B0.1` physical findings into `protocol-spec.md` / `threat-model.md`, record dual approval of all five contracts (`AB0.2`), then cross-review A's crypto/keystore/wipe/Nostr code (`AB1.1`) and run the three-phone acceptance test (`AB1.2`). Later-phase Android/hardware UI, camera QR, NFC, Wi-Fi Direct, audio modem, Meshtastic USB/BLE, amateur-radio KISS TNC, iOS host, and external security audit remain pending Person B / hardware / audit phases.

## Closed Planning Questions

These entries record accepted decisions. The build plan tracks the work to specify and verify them.

| ID | Decision recorded |
| --- | --- |
| 01 | The Markdown brief in `docs/` is authoritative. If a PDF surfaces, reconcile it once into Markdown. |
| 02 | Start at Phase 0. Write and approve the protocol spec and threat model before Phase 1. |
| 03 | A small versioned binary header, encrypted Protobuf, random 128-bit IDs, conditional LZ4, padding, and a nominal 4 KB cap. |
| 04 | Dedupe by message ID and fragment index, drop and flag conflicting content, bound partial buffers and seen state, and track delivery separately. |
| 05 | Sign immutable inner message fields. Start at seven hops and 24-hour expiry, retry with events and jittered backoff, and confirm only on a verified recipient-signed encrypted receipt. |
| 06 | libsodium via Kotlin, ephemeral X25519, XChaCha20-Poly1305, and Ed25519. Hide sender identity and signature inside ciphertext. Use Keystore wrapping, static QR or copy/paste with fingerprint verification, and add Noise in Phase 3. |
| 07 | Core defines storage and key interfaces. Room/SQLCipher and Keystore implementations live in Android and belong to A. Save before send, retry idempotently, persist recovery state, and wipe the wrapping key first. |
| 08 | Nostr first. Off closes sockets and subscriptions. Own-message mode sends own and receives addressed messages. Explicit bridge mode adds bounded forwarding for others. |
| 09 | Minimum SDK 26, latest stable target at setup, connected-device foreground service, a varied real-phone test set, and the agreed Kotlin, Gradle, lint, test, and CI stack. |
| 10 | Compose Material 3 red app-wide scheme, triple-tap wipe with a cancellable three-second countdown, backups disabled, bounded per-neighbor and per-transport traffic, requests, and blocking. |
| 11 | Phase 2 contact-only NFC tags with QR fallback, `.omb` containers and system file picker, and fountain-coded animated QR with progress. |
| 12 | Phase 3 BLE-to-Wi-Fi upgrade, Android-to-Android first, KMP-ready Kotlin core with iOS verified via shared vectors, and resumable larger transfers only on fast eligible paths. |
| 13 | Audio for tiny payloads, Meshtastic for LoRa, and a separate receive-first public signed-only amateur-radio mode. |
| 14 | Satellite uses the existing internet adapter and a slow-link profile. A dedicated adapter depends on a public, documented API. |
| 15 | Key IDs now and rotation in Phase 8, protocol v1 freeze at the end of Phase 3, in-house fuzzing and independent review, then staged distribution. |
| 16 | Two people. A owns core, simulator, Android persistence and Keystore, and Nostr. B owns UI, Android service and permissions, BLE, and real-phone tests. Both approve shared contracts and cross-review critical work. |

## Session Notes

- Use Phase 0 to specify exact interoperable values where the brief gives starting values, including header bytes, crypto construction, Nostr recipient discovery, relay bounds, and golden vectors. Freeze them with both contributors' approval.
- Record task completion with its verification evidence and next handoff. A recorded decision and a passed build milestone have separate status.
- **2026-11-27 (Person B session on `person-b/phase-0`, merged to `main` via PR #1 `3b8aa60`):** Completed `B0.2` locally, prepared `B0.1` spike documentation + on-device probe (blocked on physical phones), and prepared Person B's `AB0.1`/`AB0.2` review notes.
- **2026-11-27 (Person A session on `person-a/phase-0-contracts`, pushed at `9e94ee9`):** Completed `A0.1` and `A0.2` drafts + golden vectors, merged `origin/main` into `person-a/phase-0-contracts`, aligned `Transport` / Storage / `KeyStore` pure-Kotlin interfaces in `:core` with B's `MessagingService`, answered B's 7 open questions in `docs/phase-0-a-review-notes.md`, integrated B's threat-model inputs, and verified all lint, detekt, 20/20 unit/property/Robolectric tests, debug APK assembly, and golden vectors locally on A's machine.
- **2026-11-27 (Person A session on stacked branch `person-a/independent-phases-1-to-8`, pushed to `origin`):** Completed and locally verified all independent Person A work across Phases 1–8 (`A1.1` core/crypto/router/`CoreMessagingService`, `A1.2` simulator + shared conformance suite + 10-node flaky mesh stress simulation, `A1.3` Room/SQLCipher/AndroidKeyStore/Phase 8 key rotation/key-first panic wipe/`AndroidDataLayerFactory` in `app-android`, `A1.4` + Phase 7 Nostr transport with generation-guarded reconnect & MockWebServer relay tests, Phases 2–8 portable core engines for NFC `<1 KB` NDEF contact cards, `.omb` sneakernet, hardened LT fountain QR, resumable chunks, Binary Spray-and-Wait, Noise XX, ultrasonic tiny frames, LoRa 200B profile, amateur-radio signed-only public mode, key rotation, multi-codec Kotest fuzzing, `later-phases-protocol-extensions.md`, `core-sharing-and-v1-freeze.md`, `crypto-review-checklist.md`, and `SECURITY.md`). Verified 53/53 tests, `ktlintCheck`, `detekt`, `:app-android:assembleDebug`, and `verify_vectors.py`. Kept `person-a/phase-0-contracts` untouched at `9e94ee9` and never pushed/merged to `main`.
