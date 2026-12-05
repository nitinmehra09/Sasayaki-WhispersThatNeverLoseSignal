# Progress Tracker

## Current Phase and Goal

**Phase 0 — Foundations and specification (ACTIVE).** Person A owns core and data. Person B owns Android and radio. Do not officially close Phase 0 or mark Phase 1 gates passed until all `AB0.2` exit checks (including physical-phone `B0.1` measurements and dual contract approvals) pass. Start with [the role-specific checklist](../docs/build-plan.md#choose-your-role).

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
  - Verified Android library compatibility (`minSdk = 26`, 16 KB ELF alignment): `net.zetetic:sqlcipher-android:4.20.0@aar`, `androidx.room:room-runtime:2.8.5`, direct `AndroidKeyStore` AES-256-GCM (avoiding deprecated `androidx.security:security-crypto`), `com.goterl:lazysodium-android:5.2.0` + `lazysodium-java:5.2.0`, `at.yawk.lz4:lz4-java:1.14.1` with `safeDecompressor()` (avoiding CVE-2025-12183 on discontinued `org.lz4:lz4-java`), and `secp256k1-kmp`.
- **Person A local verification on Phase 0 branch `person-a/phase-0-contracts` (`9e94ee9`, pushed to `person-a`):**
  - Both Person A and Person B independently verified `9e94ee9` locally (`ktlintCheck` PASSED, `detekt` PASSED, **20/20 tests PASSED**, `:app-android:assembleDebug` PASSED, `python docs/vectors/verify_vectors.py` PASSED).
- **Person A independent Phase 1–8 implementation (stacked branch `person-a/independent-phases-1-to-8`, `4a98964`, awaiting `AB0.2` freeze, `B0.1` MTU confirmation, and `AB1.1` sign-off):**
  - **`A1.1` (`:core`):** Full pure-Kotlin crypto/protocol/routing core (`CryptoBackend` + `ProtocolCrypto`, `WireFrameCodec`, `ProtoCodec` + `ContactCardUriCodec`, `PlaintextContainerCodec` using safe `at.yawk.lz4:lz4-java:1.14.1` `safeDecompressor()`, `EnvelopeProcessor`, `InMemoryStores` + `InMemoryKeyStore`, `MeshAbuseGuard`, `MeshRouter` + `OutboundTransportDispatcher`, and `CoreMessagingService`). Zero `android.*` / `androidx.*` imports (`CorePurityTest` passes).
  - **`A1.2` (`:simulator`):** `LazySodiumJvmBackend`, `VirtualMeshNetwork` + `FakeTransport`, shared `TransportConformanceSuite` (`TC-01`..`TC-10`), and multi-hop / restart / dual-path dedupe scenarios (`SimulatorScenariosTest`).
  - **`A1.3` (`:app-android`, `com.omnimesh.app.data.*`):** `LazySodiumAndroidBackend`, `AndroidKeyStoreManager` (direct `AndroidKeyStore` AES-256-GCM wrapping) + `AndroidPanicWipeCoordinator` (strict Halt → Keystore key deletion BEFORE DB close and file cleanup + `.wipe_in_progress` crash-recovery sentinel), Room `2.8.5` + SQLCipher `4.20.0@aar` `OmniMeshDatabase` (9 entities, 5 DAOs), `RoomStores`, and `AndroidPersistenceAndWipeTest`.
  - **`A1.4` + Phase 7 (`:transports:internet-nostr`):** `NostrEventCodec` (`NostrLinkProfile.STANDARD` & `SATELLITE_SLOW_LINK`, NIP-01/NIP-40 expiration tag, BIP-340 throwaway per-event signing via `secp256k1-kmp`), `NostrTransport` (`OFF` zero-I/O, `OWN_MESSAGES`, `BRIDGE`, immediate socket shutdown), verified against local OkHttp MockWebServer WebSocket relay for `TC-01`..`TC-11` + Phase 7 slow-link (`NostrTransportConformanceTest`).
  - **Phases 2–8 independent portable core engines & docs (`:core`, `:simulator`, root):** `OmbBundleCodec` (Phase 2 signed `.omb`), `LtFountainCodec` (Phase 2 rateless LT fountain QR), `ResumableChunkTransfer` + `SmartDtnRouter` + `NoiseXxSession` + Kotest wire-frame fuzz test (Phase 3), `CompactRadioProfiles` (`TinyAudioFrameCodec`, `LoraNarrowLinkProfile`, Phases 4–5), `AmateurRadioPublicCodec` (Phase 6 `msg_type = 0x80` signed-only public mode rejecting encrypted payloads), `KeyRotationManager` (Phase 8), and root [SECURITY.md](../SECURITY.md).
  - *Windows Robolectric note from Person A:* On Windows user profiles containing spaces, passing `-Duser.home=<8.3-short-path>` and `-Djava.io.tmpdir=<8.3-short-path>\AppData\Local\Temp` avoids Robolectric 4.16 URL-encoding issues.
- **Person B independent Phase 1–8 implementation (branches `person-b/phase-1-independent` `978c2f2` & `person-b/phases-2-8-independent` `e928380`, pushed to `origin`):**
  - **`B1.1` / `B1.4` (Android UI, Red Internet Mode, Contacts/QR/Requests/Wipe):** `FakeMessagingService`, full Compose Material 3 chat/contacts/settings/pipes UI, animated normal + red alert `OmniMeshTheme` with haptics, plain-language First-Use & Bridge disclosure dialogs, user-editable `wss://` relay list, static QR generation (`zxing-core`), 6×5 fingerprint verification, `KEY_CHANGED` banner, Message Requests & Block controls, and triple-tap → cancellable 3-second countdown → `"Device Wiped — Start Fresh"` flow.
  - **`B1.2` (`:transports:ble-mesh`):** `BleLinkFrameCodec` / `BleLinkReassembler` (MTU-adaptive link sub-chunking down to MTU 23), `BleEphemeralPeerRegistry` (rotating 8-byte ephemeral IDs, 6-peer cap, per-peer rate cap), `BleRawFrameEngine`, `AndroidBleRadioBridge` (fixed Service UUID hardware `ScanFilter`, GATT server/client, MTU 517, non-fatal permission/radio handling), Kotest MTU property tests, and raw-frame conformance tests.
  - **`B1.3` (`OmniMeshPermissions`, `MeshForegroundService`):** API 26–36 runtime permissions and `connectedDevice` foreground service showing offline `"Mesh running"` vs. red colorized `"Internet mode ON"` / `"BRIDGING for others"` notification with one-tap `"Turn off"` action (excluding private content per `T-21`).
  - **Phases 2–8 Android/device transport modules & iOS starter:** `:transports:sneakernet` (`SneakernetStorageAdapter`), `:transports:qr-optical` (`AnimatedQrTransferController`), `:transports:nfc` (`NfcContactExchangeAdapter`), `:transports:wifi` (`WifiUpgradeCoordinator`), `app-ios/` native SwiftPM/SwiftUI starter, `:transports:audio-ultrasonic` (`UltrasonicAudioAdapter`), `:transports:lora-bridge` (`MeshtasticBridgeAdapter`), `:transports:radio-audio` (`RadioPublicAudioAdapter`), `SatelliteProfileController`, `BatteryDutyCyclePolicy`, `TransportsHubScreen`, `OnboardingDialog`, R8 `proguard-rules.pro`, `.github/workflows/release-apk.yml`, and [release-checklist.md](../docs/release-checklist.md).
- **Person B real-core integration wiring & `AB1.1` cross-review (branch `person-b/integration-wiring`, merging `4a98964` + `e928380`, awaiting Person A review, `AB0.2` freeze, and physical-device runs):**
  - **`B1.2` + `AB1.1` (`BleMeshTransport` + shared conformance):** Implemented `BleMeshTransport : com.omnimesh.core.transport.Transport` wrapping `BleRawFrameEngine` and verified it directly against Person A's exact shared `TransportConformanceSuite.runAllCommonChecks` (`TC-01`..`TC-10` at MTU 247 link-fragmentation) in `BleSharedTransportConformanceTest` — Fake (`:simulator`), BLE (`:transports:ble-mesh`), and Nostr (`:transports:internet-nostr`) now ALL pass the exact same shared conformance suite!
  - **`B1.3` + `B1.4` real Android app container (`OmniMeshAppContainer.kt`):** Wired `AndroidOmniMeshService : MessagingService`, `OmniMeshServiceLocator`, `MainActivity`, and `MeshForegroundService` directly to Person A's `CoreMessagingService`, `OmniMeshDatabase` (Room + SQLCipher), `RoomStores`, `AndroidKeyStoreManager`, `AndroidPanicWipeCoordinator` (running `recoverInterruptedWipeIfNeeded()` on startup BEFORE opening DB, strict key-first wipe, and clean fresh-DB/fresh-identity re-bootstrap on `"Start Fresh"`), `LazySodiumAndroidBackend`, `NostrTransport`, and Person B's `BleMeshTransport`.
  - **Phase 2 / Phase 6 / Phase 7 real core bridges:** Wired `SatelliteProfileController` directly to `NostrTransport.setLinkProfile(NostrLinkProfile.SATELLITE_SLOW_LINK | STANDARD)`; bridged `AnimatedQrTransferController` to Person A's real `LtFountainEncoder`/`LtFountainDecoder`; wired `TransportsHubScreen` `.omb` import to `OmbBundleCodec.importAndValidateBundle`; wired `RadioPublicAudioAdapter` to `AmateurRadioPublicCodec.decodeAndVerify` + encrypted v1 header rejection.
  - **`AB1.1` security cross-review & integration blocker fix ([phase-1-b-security-cross-review.md](../docs/phase-1-b-security-cross-review.md)):** Cross-reviewed Person A's crypto, Room/SQLCipher/Keystore/wipe, and Nostr code; identified and fixed a real integration blocker in `RoomQueueStore.enqueueRelayFrame` / `QueueEntryEntity.toModel()` (composite relay key mismatch that prevented third-party relay forwarding via Room, fixed to match `InMemoryQueueStore` for Person A's review) and documented 3 non-blocking hardening/alignment items (`@Volatile` on `NostrTransport.config`, persistent `localDisplayName`/`isRead`/`pendingOutboundCount`).
  - **End-to-end real-stack Android verification (`RealAppIntegrationTest`):** Verified 3-node offline BLE relay (`A -> B(Room) -> C`) with opaque forwarding and signed delivery receipt, save-before-send survival across cold process restart, key-first panic wipe (`DELETE_KEYSTORE_KEY` BEFORE `CLOSE_DATABASE`) + `"Start Fresh"` brand-new identity, Internet Mode disclosure enforcement + Satellite 256 B slow-link + immediate opt-out preserving BLE, Phase 2 LT fountain QR recovery under ~33% frame loss, and Phase 6 amateur radio signed-only public mode rejecting encrypted v1 frames.
  - **Combined local verification on `person-b/integration-wiring` (2026-11-27, JDK 21.0.10, Android SDK 36):**
    - `ktlintCheck` across all 12 Gradle modules: **PASSED**
    - `detekt` across all 12 Gradle modules: **PASSED (0 issues)**
    - Unit, Kotest property/fuzz, MockWebServer, shared conformance, and Robolectric full-stack integration tests across all 12 Gradle modules: **77/77 PASSED (0 failures, 0 errors, 0 skipped)**:
      - `:core:test` **26/26** (`ContractAlignmentTest` 5, `GoldenVectorsAndCoreTest` 6, `Phases2To8CoreTest` 7, `CorePurityTest` 1, `MessagingServiceContractTest` 7)
      - `:simulator:test` **7/7** (`LaterPhasesSimulationTest` 2, `SimulatorModuleTest` 1, `SimulatorScenariosTest` 4)
      - `:transports:internet-nostr:test` **3/3** (`NostrTransportConformanceTest` 2, `NostrTransportModuleTest` 1)
      - `:transports:ble-mesh:testDebugUnitTest` **11/11** (`BleLinkFrameCodecTest` 3, `BleMeshTransportModuleTest` 1, `BleRawFrameConformanceTest` 5, `BleSharedTransportConformanceTest` 2 running Person A's `TransportConformanceSuite`)
      - `:app-android:testDebugUnitTest` **20/20** (`BleSpikeConfigTest` 5, `FakeMessagingServiceTest` 3, `MainActivityRobolectricTest` 1, `MeshForegroundServiceRobolectricTest` 3, `RealAppIntegrationTest` 4, `SatelliteAndBatteryPolicyTest` 2, `AndroidPersistenceAndWipeTest` 2)
      - Phase 2–6 Android transport modules **10/10** (`:transports:sneakernet` 2, `:transports:nfc` 2, `:transports:wifi` 2, `:transports:qr-optical` 1, `:transports:audio-ultrasonic` 1, `:transports:lora-bridge` 1, `:transports:radio-audio` 1)
    - `:app-android:assembleDebug`: **PASSED** (`app-android-debug.apk` built)
    - `:app-android:assembleRelease` (R8 minification + resource shrinking + `lintVitalRelease` with Room, SQLCipher, LazySodium, JNA, secp256k1, OkHttp, Compose): **PASSED** (`app-android-release-unsigned.apk` built)
    - `python docs/vectors/verify_vectors.py`: **PASSED**
- **Unified 12-module final build & `AB1.1` resolution (branch `integration/final-unified-build` off `main` `82f09ed`):**
  - **Merged Person A `894e1bc` hardening & bug fixes onto `origin/main` (`82f09ed`):**
    - `NfcContactPayloadCodec` (Phase 2 pure-Kotlin `< 1 KB` NDEF RTD-URI contact codec), hardened `LtFountainCodec` frame bounds against OOM/DoS, `MeshRouter` blocked-sender no-relay fix + auto-off transport shutdown, `OutboundTransportDispatcher` multi-hop fan-out fix (`.count { ... } > 0` instead of short-circuit `.any`), lazy `secp256k1` init in `NostrEventCodec`, Phase 8 `AndroidKeyStoreManager.rotateIdentityAndSignStatement` persisting up to 4 retired X25519 keys across restarts, `AndroidDataLayerFactory`, `SecurityAndFuzzingTest` (6 tests), `MeshStressSimulationTest` (2 tests), and Phase 3/8 docs ([later-phases-protocol-extensions.md](../docs/later-phases-protocol-extensions.md), [core-sharing-and-v1-freeze.md](../docs/core-sharing-and-v1-freeze.md), [crypto-review-checklist.md](../docs/crypto-review-checklist.md)).
  - **Resolved ALL `AB1.1` security cross-review findings ([phase-1-b-security-cross-review.md](../docs/phase-1-b-security-cross-review.md)):**
    - **Finding 1 (preserved):** `RoomQueueStore` composite 17-byte relay key fix verified.
    - **Finding 2 (resolved):** `@Volatile` on `NostrTransport.config` and `profile` + generation-guarded `RelayListener`.
    - **Finding 3 (resolved):** Persistent `localDisplayName` in `AppSettings`/`AppSettingsEntity`/`RoomSettingsStore`, persistent `isRead`/`markConversationRead`/`observeUnreadCounts` and `observePendingCountsByPeer` in `MessageStore`/`MessageEntity`/`RoomMessageStore`/`CoreMessagingService`, verified across Room DB close/reopen in `AndroidPersistenceAndWipeTest`.
  - **Resolved real-device runtime & CI gaps:**
    - Added missing `android.permission.INTERNET` and `android.permission.ACCESS_NETWORK_STATE` (required for opt-in Nostr on real Android devices) plus optional `android.permission.NFC` (`required="false"`) to `app-android/src/main/AndroidManifest.xml`.
    - Added 30-second periodic background maintenance tick in `MeshForegroundService` calling `AndroidOmniMeshService.processDueQueueAndTimers()` so DTN retries and Internet auto-off timers execute while backgrounded, and exposed `rotateIdentityAndSignStatement(...)` on `AndroidOmniMeshService`.
    - Hardened `.github/workflows/ci.yml` and `.github/workflows/release-apk.yml` with `--max-workers=1` for Detekt 2.0.0-alpha.4 stability and added `python3 docs/vectors/verify_vectors.py` to CI.
  - **Full 12-module unified verification (2026-11-27, JDK 21.0.10, Android SDK 36):**
    - `ktlintCheck` across all 12 Gradle modules: **PASSED**
    - `detekt` across all 12 Gradle modules: **PASSED (0 issues)**
    - All unit, Kotest property/fuzz, stress simulation, MockWebServer, shared conformance, and Robolectric full-stack integration tests across all 12 Gradle modules: **88/88 PASSED (0 failures, 0 errors, 0 skipped)**:
      - `:core:test` **32/32** (`ContractAlignmentTest` 5, `GoldenVectorsAndCoreTest` 6, `Phases2To8CoreTest` 7, `SecurityAndFuzzingTest` 6, `CorePurityTest` 1, `MessagingServiceContractTest` 7)
      - `:simulator:test` **9/9** (`LaterPhasesSimulationTest` 2, `MeshStressSimulationTest` 2, `SimulatorModuleTest` 1, `SimulatorScenariosTest` 4)
      - `:transports:internet-nostr:test` **3/3** (`NostrTransportConformanceTest` 2, `NostrTransportModuleTest` 1)
      - `:transports:ble-mesh:testDebugUnitTest` **11/11** (`BleLinkFrameCodecTest` 3, `BleMeshTransportModuleTest` 1, `BleRawFrameConformanceTest` 5, `BleSharedTransportConformanceTest` 2)
      - `:app-android:testDebugUnitTest` **23/23** (`BleSpikeConfigTest` 5, `AndroidPersistenceAndWipeTest` 5, `FakeMessagingServiceTest` 3, `MainActivityRobolectricTest` 1, `MeshForegroundServiceRobolectricTest` 3, `RealAppIntegrationTest` 4, `SatelliteAndBatteryPolicyTest` 2)
      - Phase 2–6 Android transport modules **10/10** (`:transports:sneakernet` 2, `:transports:nfc` 2, `:transports:wifi` 2, `:transports:qr-optical` 1, `:transports:audio-ultrasonic` 1, `:transports:lora-bridge` 1, `:transports:radio-audio` 1)
    - `:app-android:assembleDebug`: **PASSED** (`app-android-debug.apk`, 29,936,998 bytes)
    - `:app-android:assembleRelease` (R8 minification + resource shrinking + `lintVitalRelease`): **PASSED** (`app-android-release-unsigned.apk`, 18,022,003 bytes)
    - `python docs/vectors/verify_vectors.py`: **PASSED**
- **All 8 Known Transport Gaps + Phase 8 Key Rotation UI + iOS Wire Header Parity (branch `integration/complete-all-transports` off `main` `e2de837`, awaiting user merge & physical hardware acceptance):**
  - **Gap 1 — Satellite Slow-Link (code + isolated automated verification PASSED):**
    - Fixed the `256 B` vs `408 B` minimum encrypted frame mismatch in `NostrEventCodec.kt` (`NostrLinkProfile.SATELLITE_SLOW_LINK_MAX_FRAME_BYTES = 408`, exact minimum encrypted v1 frame size: 32 B header + 320 B bucket + 56 B AEAD/ephemeral key) while continuing to reject `480 B` multi-fragment frames and keeping `allowBridging = false` and `allowLargeTransfers = false`.
    - Verified in `Phase2To7TransportsIntegrationTest` with BLE completely disabled (`DisabledBleBridge`) over a local MockWebServer relay: short encrypted message + signed `INTERNET_NOSTR` delivery receipt travel end-to-end over Slow-Link, `sendBridged` stays paused (`SendResult.Unavailable`), and switching back to Standard mode restores `480 B` multi-fragment delivery.
  - **Gap 2 — Sneakernet `.omb` (code + isolated automated verification PASSED):**
    - Added `QueueStore.listPendingEntries(nowWallMs, limit)` across `:core` (`StorageContracts`, `InMemoryStores`) and `:app-android` (`OmniMeshDatabase`, `RoomStores`), plus `OmbBundleBridge` wired into `CoreMessagingService` and `AndroidOmniMeshService`.
    - Exports real queued encrypted frames into signed `.omb` bundles, verifies bundle signatures on import (rejecting tampered bundles), deduplicates via `SeenCache` / `MessageStore`, and delivers imported messages directly into chat (`TransportKind.SNEAKERNET`). Verified in `Phase2To7TransportsIntegrationTest` with BLE off & Internet OFF (reimport produces 0 duplicates).
  - **Gap 3 — Animated QR (code + isolated automated verification PASSED):**
    - Added live Compose LT fountain QR emitter (`AnimatedQrDisplayDialog.kt`, ~4 fps cycling with Pause/Resume/Next) and extended Camera2 + ZXing `QrScannerActivity` with `MODE_FOUNTAIN_STREAM` continuous fountain decoding via `AnimatedQrTransferController.coreFountainDecoderBridge`.
    - Verified in `Phase2To7TransportsIntegrationTest` with BLE off: real encrypted `.omb` bundle survives ~33% dropped frames and delivers directly into chat (`TransportKind.QR_OPTICAL`).
  - **Gap 4 — Android NFC Contact Reading (code + isolated automated verification PASSED):**
    - Added `AndroidNfcContactReader.kt` (foreground `NfcAdapter.enableReaderMode` + `ACTION_NDEF_DISCOVERED` intent parser), added `omnimesh://c` NDEF intent filter and permissions to `AndroidManifest.xml`, and wired `MainActivity` + `OmniMeshApp` to auto-import tapped contact cards while preserving static QR fallback.
    - Verified in `Phase2To7TransportsIntegrationTest`: NDEF message matches `NfcContactPayloadCodec`, parses via `AndroidNfcContactReader.parseNdefFromIntent`, and imports directly into Room contacts.
  - **Gap 5 — Wi-Fi Direct / Aware + Resumable TCP Transfer (code + loopback TCP verification PASSED):**
    - Added real Android `WifiP2pManager` peer discovery & group connection controller (`AndroidWifiDirectBridge.kt`) and real TCP resumable file transfer (`WifiResumableServer` / `WifiResumableClient` in `WifiResumableSocketTransfer.kt`) wired to `ResumableChunkSplitter`, `ResumableChunkReceiver`, and `WifiUpgradeCoordinator`, integrated into `TransportsHardwareCards.kt`.
    - Verified in `WifiResumableSocketTransferTest`: real loopback TCP (`127.0.0.1`) transfers 96 KB (6 × 16 KB chunks), aborts after 2 chunks, resumes transferring ONLY the remaining 4 chunks, and passes full SHA-256 bit-for-bit verification.
  - **Gap 6 — Ultrasonic Audio Modem (code + noisy PCM16 verification PASSED):**
    - Replaced placeholder with real 44.1 kHz BFSK (`17.2 kHz` / `18.4 kHz`) Goertzel matched-filter modem (`UltrasonicFskModem.kt` + `AndroidUltrasonicAudioModem` using `AudioTrack` / `AudioRecord`) with sync preamble, Hann windowing, CRC-16, and RMS noise-floor measurement; wired into `TransportsHardwareCards.kt`.
    - Verified in `UltrasonicFskModemTest`: modulates & demodulates a 49-byte `TinyAudioFrame` across noisy/attenuated PCM16 with zero false positives on pure noise.
  - **Gap 7 — LoRa / Meshtastic Hardware Bridge & `BLE -> LoRa -> BLE` Route (code + 4-node isolated integration verification PASSED):**
    - Replaced mock bridge with real Meshtastic protobuf (`ToRadio`/`FromRadio`/`MeshPacket`/`Data`, `portnum = 256 PRIVATE_APP`) + USB-OTG `0x94 0xC3` serial framing (`MeshtasticProtobufCodec.kt`), real Android BLE GATT (`ToRadio`/`FromRadio`/`FromNum`) + `UsbManager` bridge (`AndroidMeshtasticHardwareBridge.kt`), and full `LoraMeshTransport : Transport` (`LoraMeshTransport.kt`) sub-segmenting `<= 480 B` frames into `<= 200 B` LoRa packets; wired into `TransportsHardwareCards.kt`.
    - Verified in `LoraProtobufAndTransportTest` (408 B frame -> 3 × `<= 200 B` LoRa packets -> reassembled) and `BleLoraMixedRouteIntegrationTest` (4 isolated `AndroidOmniMeshService` nodes with Internet OFF and segmented BLE islands `{A,B}` / `{C,D}`: encrypted message and signed `DeliveryState.Delivered` receipt cross `A --BLE--> B --LoRa (<= 200 B Meshtastic protobuf)--> C --BLE--> D`).
  - **Gap 8 — Amateur Radio Audio AFSK-1200 / KISS TNC Modem (code + noisy PCM16 verification PASSED):**
    - Replaced placeholder with real Bell 202 AFSK-1200 (1,200 / 2,200 Hz Goertzel) + KISS TNC (`0xC0`/`0xDB`) modem (`AcousticAfskRadioModem.kt` + `AndroidAcousticRadioModem` using `AudioTrack` / `AudioRecord`), wired into `TransportsHardwareCards.kt` while preserving the amber `"PUBLIC, not encrypted"` warning, encrypted-frame rejection, and licensed transmit authorization.
    - Verified in `AcousticAfskRadioModemTest`: noisy PCM16 AFSK decode + Ed25519 signature verification via `RadioPublicAudioAdapter`, plus strict `EncryptedPayloadForbiddenInPublicModeException` rejection of encrypted v1 frames over AFSK audio.
  - **Phase 8 Key Rotation UI & iOS Wire Header Parity:**
    - Added Phase 8 **Identity Key Rotation** card in `SettingsScreen.kt` wired to `AndroidOmniMeshService.rotateIdentityAndSignStatement()` and verified dual-signed verification + identity update in `BleLoraMixedRouteIntegrationTest`.
    - Added Swift v1 32-byte wire header parser (`app-ios/Sources/OmniMeshIOSCore/OmniMeshWireHeader.swift`) and unit test (`OmniMeshIOSCoreTests.swift`) — pending macOS `swift test` execution.
  - **Full 12-module verification on `integration/complete-all-transports` (2026-11-28, JDK 21, Android SDK 36):**
    - `ktlintCheck` across all 12 Gradle modules: **PASSED (0 violations)**
    - `detekt` across all 12 Gradle modules: **PASSED (0 issues)**
    - All unit, property/fuzz, stress simulation, MockWebServer, loopback TCP, PCM16 DSP, shared conformance, and Robolectric E2E tests across all 12 modules: **100/100 PASSED across 36 test XML suites (0 failures, 0 errors, 0 skipped)**:
      - `:core:test` **32/32**
      - `:simulator:test` **9/9**
      - `:transports:internet-nostr:test` **3/3**
      - `:transports:ble-mesh:testDebugUnitTest` **11/11**
      - `:transports:sneakernet:testDebugUnitTest` **2/2**
      - `:transports:qr-optical:testDebugUnitTest` **1/1**
      - `:transports:nfc:testDebugUnitTest` **2/2**
      - `:transports:wifi:testDebugUnitTest` **3/3**
      - `:transports:audio-ultrasonic:testDebugUnitTest` **3/3**
      - `:transports:lora-bridge:testDebugUnitTest` **3/3**
      - `:transports:radio-audio:testDebugUnitTest` **2/2**
      - `:app-android:testDebugUnitTest` **29/29** (includes `Phase2To7TransportsIntegrationTest` 4/4, `BleLoraMixedRouteIntegrationTest` 2/2, `RealAppIntegrationTest` 4/4, `AndroidPersistenceAndWipeTest` 5/5)
    - `:app-android:assembleDebug`: **PASSED** (`app-android-debug.apk`, 30,286,859 bytes)
    - `:app-android:assembleRelease` (R8 minification + resource shrinking + `lintVitalRelease`): **PASSED** (`app-android-release-unsigned.apk`, 18,087,923 bytes)
    - `python docs/vectors/verify_vectors.py`: **PASSED** (`ALL CHECKS PASSED`)

## Main Branch Build Verification (2026-12-05)

- The three older integration and Phase 0 branches were already in `main`'s history. Person A's Phase 1–8 changes were integrated in `254e2e9`. The branch merge records the original commit while retaining the later Room, message state, and relay fixes on `main`.
- The Internet Mode integration test now waits for the app's consent state and checks that a local WebSocket relay connects and closes. The radio modem checks frame CRC at bounded clock offsets and has repeatable tests for both directions of 0.15% drift.
- Local verification passed for all 106 Gradle tests, ktlint, Detekt, the debug APK build, the golden vectors, and the website production build. GitHub Actions records the [CI result and downloadable APK for `main`](https://github.com/nitinmehra09/OmniMesh/actions/workflows/ci.yml?query=branch%3Amain).

## In Progress / Pending Verification (Hardware, External & Dual-Approval Gates)

> **Honesty boundary:** Automated unit, DSP, loopback TCP, MockWebServer, and Robolectric tests above verify the real code paths in software, but **do NOT count as live hardware/field transport acceptance**. Only `emulator-5554` was attached during this run (`0` physical phones, no ESP32 LoRa nodes, no NFC tags, no radio receiver, and Windows host without macOS/Xcode).

- **`B0.1` & `AB1.2` (Physical 3-Phone BLE Relay — Hardware-blocked):** Earlier user testing on `main` (`e2de837`) verified 2-phone offline BLE messaging + receipt; full 3-phone airplane-mode relay (`A → B → C`) and API tier matrix (API 26–30, API 31–33, API 34–36) remain pending physical phones.
- **`AB0.2` (Dual-Contributor Contract Freeze — Pending):** Requires second contributor's recorded approval on all five contracts + confirmation of `CANONICAL_FRAG_PAYLOAD_BYTES` after physical `B0.1` tier measurements.
- **Physical Hardware Acceptance for Gaps 1–8 (Pending real hardware):**
  1. **Gap 1 (Satellite Slow-Link):** Field test over a real throttled/satellite link with BLE off.
  2. **Gap 2 (Sneakernet `.omb`):** Transfer real `.omb` file between two offline physical Android phones and verify reimport produces 0 duplicates.
  3. **Gap 3 (Animated QR):** Live screen-to-camera fountain QR transfer between two physical phones with missed frames.
  4. **Gap 4 (NFC):** Tap a real NDEF tag (`omnimesh://c/v1/...`) on a physical NFC-capable Android phone.
  5. **Gap 5 (Wi-Fi Direct / Aware):** Real two-phone Wi-Fi Direct peer discovery, mid-transfer disconnect, resume, and SHA-256 check.
  6. **Gap 6 (Ultrasonic Audio):** Real speaker-to-microphone quiet-room transfer of a `<= 50 B` payload between two different physical phone models.
  7. **Gap 7 (LoRa / Meshtastic):** Real BLE GATT / USB-OTG link to physical ESP32 Meshtastic radios verifying encrypted message across physical `BLE → LoRa → BLE` and 1 km range.
  8. **Gap 8 (Amateur Radio Audio):** Real acoustic/radio receive test decoding a transmitted signed-only AFSK-1200 frame while verifying amber public-mode banner, encrypted rejection, and licensed transmit guard.
- **Platform & External Security Gates (Pending):**
  - macOS Xcode/SwiftPM `swift test` and physical Android ↔ iOS BLE exchange for `app-ios/` (Phase 3).
  - Physical device battery drain measurement, TalkBack/WCAG accessibility audit, and on-device StrongBox/TEE Keystore + key-first panic wipe verification.
  - Independent third-party cryptographic and protocol security audit before public release (Phase 8).

## Open Items (`⚠ OPEN`)

- `⚠ OPEN` (**Phase 0 / B0.1 → AB0.1 — Owner: B, then A & B**): Run the built-in BLE spike probe on 2–3 physical Android phones across tiers (API 26–30, API 31–33, API 34+) and confirm whether `CANONICAL_FRAG_PAYLOAD_BYTES` stays `448` B (`480` B frame) or drops to `200` B (`232` B frame). Regenerate golden vectors if adjusted before `AB0.2`.
- ~~`⚠ OPEN` (**Phase 0/1 / AB0.1 & AB1.1 — Owner: A**)~~ **RESOLVED on `integration/final-unified-build`**: Preserved Person B's `RoomQueueStore` relay-key fix, added `@Volatile` + generation guard on `NostrTransport`, and persisted `localDisplayName`, `isRead`/`markConversationRead`, and per-conversation `pendingOutboundCount` across Room DB restarts (`AndroidPersistenceAndWipeTest` 5/5).
- `⚠ OPEN` (**Phase 0 / AB0.2 — Owner: A & B**): Use the CI result on `main` for build evidence and record both contributors' approvals on all five contracts.
- `⚠ OPEN` (**Phase 1 / AB1.2 — Owner: B with A**): Execute the 3-phone physical airplane-mode relay acceptance test and record device models, Android versions, and outcomes.

## Next Up & Handoffs

1. **Person B (hardware run):**
   - Connect 2–3 physical Android phones across tiers (API 26–30, API 31–33, API 34+), install `app-android-debug.apk`, run `B0.1` BLE Spike + `AB1.2` 3-phone airplane-mode relay + StrongBox/SQLCipher smoke test, and record hardware evidence.
2. **Handoff to Person A (`AB0.1` / `AB1.1` review & fixes):**
   - Review [phase-0-b-review-notes.md](../docs/phase-0-b-review-notes.md) and [phase-1-b-security-cross-review.md](../docs/phase-1-b-security-cross-review.md) (including Finding 1 `RoomStores.kt` relay fix, Finding 2 `@Volatile` on `NostrTransport.config`, and Finding 3 persistent `localDisplayName`/`isRead`/`pendingOutboundCount`).
3. **Both (`AB0.2` → `AB1.1` → `AB1.2`):**
   - Confirm `B0.1` physical findings, record dual approval on all five contracts, confirm green remote CI, complete the 3-phone `AB1.2` acceptance test, and advance phases cleanly.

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

- **2026-12-05 (Person B UI preview):** Shared the soft-blue light and black-and-silver dark palettes across Android and the landing page. Built `0.2.1-pre-gate` with the previous preview's signing certificate. Verified the upgrade, Chats in both modes, Contacts, and Settings on an Android 15 emulator. Browser checks covered both website themes, message replay, the route controls, and the APK download at five viewport sizes. Physical device acceptance continues under `B0.1` and `AB1.2`.

- Use Phase 0 to specify exact interoperable values where the brief gives starting values, including header bytes, crypto construction, Nostr recipient discovery, relay bounds, and golden vectors. Freeze them with both contributors' approval.
- Record task completion with its verification evidence and next handoff. A recorded decision and a passed build milestone have separate status.
- **2026-11-27 (Person B session on `person-b/phase-0`, merged to `main` via PR #1 `3b8aa60`):** Completed `B0.2` locally, prepared `B0.1` spike documentation + on-device probe (blocked on physical phones), and prepared Person B's `AB0.1`/`AB0.2` review notes.
- **2026-11-27 (Person A session on `person-a/phase-0-contracts`, pushed at `9e94ee9`):** Completed `A0.1` and `A0.2` drafts + golden vectors, merged `origin/main`, aligned `Transport` / Storage / `KeyStore` contracts, answered B's 7 open questions in `docs/phase-0-a-review-notes.md`, integrated B's threat-model inputs, and verified 20/20 tests, lint, detekt, debug APK, and golden vectors locally.
- **2026-11-27 (Person B `AB0.1` review & independent Phase 1–8 branches `person-b/phase-0` `0d40c4b`, `person-b/phase-1-independent` `978c2f2`, `person-b/phases-2-8-independent` `e928380`):** Verified `9e94ee9`, recorded `AB0.1` review notes, implemented all independent Person B Phase 1–8 Android UI, BLE engine, foreground service, Phase 2–8 transport modules, iOS starter, and release packaging (`42/42` tests, debug & release APKs passing), and pushed to `origin`.
- **2026-11-27 (Person A independent Phase 1–8 branch `person-a/independent-phases-1-to-8` `4a98964`):** Implemented and verified all independent Person A work across Phases 1–8 (`43/43` tests, `ktlintCheck`, `detekt`, debug APK, golden vectors).
- **2026-11-27 (Person B integration wiring & `AB1.1` cross-review on `person-b/integration-wiring`):** Merged Person A's `4a98964` with Person B's `e928380`, implemented `BleMeshTransport : Transport` passing Person A's shared `TransportConformanceSuite` (`TC-01`..`TC-10`), wired `AndroidOmniMeshService` + `MainActivity` + `MeshForegroundService` to Person A's real core/Room/SQLCipher/Keystore/Nostr, bridged Phase 2/6/7 real core codecs & Satellite slow-link profile, fixed the `RoomQueueStore` third-party relay key bug caught during cross-review, wrote [phase-1-b-security-cross-review.md](../docs/phase-1-b-security-cross-review.md), and verified all 12 Gradle modules (**77/77 tests PASSED**, `ktlintCheck` PASSED, `detekt` PASSED with 0 issues, debug + R8 release APKs built, golden vectors PASSED). Committed locally on `person-b/integration-wiring` only; left push/merge to the user.
