# Progress Tracker

## Current Phase and Goal

**Phase 0 — Foundations and specification (ACTIVE).** Person A owns core and data. Person B owns Android and radio. Do not start Phase 1 until all `AB0.2` exit checks pass. Start with [the role-specific checklist](../docs/build-plan.md#choose-your-role).

## Completed

- Created the six OmniMesh context documents using the project brief and the methodology ZIP's reading order.
- Recorded the team's answers to all 16 original planning questions. The [Markdown project brief](../docs/OmniMesh-Project-Doc.md) is now the source of truth in the repository.
- Replaced the proposed staffing options with the confirmed two-person split and documented ownership, dependencies, verification, and exit gates in the [build plan](../docs/build-plan.md).
- **`B0.2` (Person B, branch `person-b/phase-0`) — App-facing contract, multi-module Android/Gradle skeleton, and CI setup:**
  - Drafted the `MessagingService` contract in [messaging-service.md](../docs/contracts/messaging-service.md) and pure-Kotlin interfaces/models in `core/src/main/kotlin/com/omnimesh/core/service/` (covering identity, contacts, requests, fingerprint verification, key-change warnings, chat & delivery states including `WaitingInternetOff` and `SentUnconfirmed`, transport/mesh status, global internet consent + bridge opt-in + editable Nostr relays + immediate disable, and panic wipe).
  - Set up the Gradle 9.4.1 Kotlin DSL + version catalog (`gradle/libs.versions.toml`) multi-module skeleton (`:core`, `:transports:ble-mesh`, `:transports:internet-nostr`, `:simulator`, `:app-android`) with `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36` (Android 16 stable), Compose Material 3 normal + red alert theme tokens, `android:allowBackup="false"`, `ktlint`, `detekt`, JUnit 4/5, Kotest property tests, Robolectric (SDK 36), and GitHub Actions CI ([ci.yml](../.github/workflows/ci.yml)).
  - Documented the verified build, lint, and test commands in [code-standards.md](code-standards.md).
  - **Local verification passed (2026-11-27, `--rerun-tasks`):**
    - `ktlintCheck` across all 5 modules: **PASSED**
    - `detekt` across all 5 modules: **PASSED**
    - Unit, Kotest property, and Robolectric tests: **15/15 PASSED** (`:core:test` 6/6 including `CorePurityTest` enforcing zero `android.*` imports in `:core`; `:app-android:testDebugUnitTest` 6/6 including Robolectric SDK 36 manifest backup-disabled check; `:transports:ble-mesh:testDebugUnitTest` 1/1; `:transports:internet-nostr:test` 1/1; `:simulator:test` 1/1)
    - `:app-android:assembleDebug`: **PASSED** (`app-android-debug.apk` assembled)

## In Progress / Pending Verification

- **`B0.1` (Person B — BLOCKED on physical devices):** `adb devices -l` reported `0` attached phones on 2026-11-27. Created the test matrix and procedure in [ble-feasibility-spike.md](../docs/ble-feasibility-spike.md) and built an isolated on-device BLE feasibility probe (`app-android` `com.omnimesh.app.spike`, covering API 26–36 runtime permissions, `connectedDevice` foreground service, advertising with rotating ephemeral ID, `ScanFilter` discovery, GATT echo server, MTU negotiation, and `64B`/`180B`/`240B`/`512B` raw-frame ping/pong). Physical 2–3 phone measurements across vendors/OS tiers remain pending.
- **GitHub Actions remote CI run (Pending push/PR):** `.github/workflows/ci.yml` is configured and all commands pass locally on `person-b/phase-0`; remote GitHub Actions execution is pending Person B pushing the branch / opening a PR.
- **`A0.1` and `A0.2` (Person A — reviewed by Person B on `nitinmehra09/OmniMesh` `person-a/phase-0-contracts` `9e94ee9`):**
  - Person B independently verified `docs/vectors/verify_vectors.py` (`ALL CHECKS PASSED`) and built `9e94ee9` locally on Person B's machine (`ktlintCheck` PASSED, `detekt` PASSED, **20/20 tests PASSED**, `:app-android:assembleDebug` PASSED). Both contributors have now confirmed building and running the combined project.
  - Person B recorded acceptance of all 7 answers to `MessagingService` open questions (`docs/contracts/messaging-service.md` §4), answers to Person A's remaining `AB0.1` open items, and 6 specific pre-freeze alignment fixes for Person A in [phase-0-b-review-notes.md](../docs/phase-0-b-review-notes.md).
- **`AB0.1` and `AB0.2` (Joint — Both reviews exchanged; awaiting 6 alignment fixes, `B0.1` physical phone results, dual contract freeze, and passing remote CI):**
  - Remaining before `AB0.2` can close Phase 0:
    1. Person A resolves the 6 alignment catches in [phase-0-b-review-notes.md](../docs/phase-0-b-review-notes.md) §1.3 (`localDisplayName`, `isRead`/`markConversationRead`, `acknowledgeKeyChange`, delivery timestamps, doc-vs-Kotlin code block sync, `protocol-spec.md` §7.2 draft aside cleanup) and merges `person-a/phase-0-contracts` with passing GitHub Actions CI.
    2. Person B runs `B0.1` on 2–3 physical Android phones and confirms final `CANONICAL_FRAG_PAYLOAD_BYTES` (`448` B vs `200` B).
    3. Both contributors record dual approval on all five contracts (`Wire format`, `Transport`, `MessagingService`, `Storage interfaces`, `KeyStore`).
- **Pre-Freeze Independent Phase 1 Work (Person B, branch `person-b/phase-1-independent` — explicitly built ahead of `AB0.2` at contributor's request; Phase 0 remains ACTIVE and Phase 1 checkboxes stay unchecked until `AB0.2` passes & real-core/phone verification completes):**
  - **`B1.1` (Fake-service Android UI — Built & verified locally):** Implemented `FakeMessagingService` (`app-android` `com.omnimesh.app.fake`) with deterministic test/simulation controls and full Compose Material 3 chat list, conversation thread, send box with `3,584`-byte UTF-8 counter, delivery states (`Queued`, `"Waiting: internet mode is off"`, `Sent`, `"Sent, unconfirmed"`, `Delivered`), persistent per-message Internet badge, always-visible status banner, and quick Internet toggle.
  - **`B1.2` (BLE raw-frame engine & conformance harness — Standalone layer built & verified locally; `Transport` wrapper + physical phone runs pending `AB0.2` & phones):** Implemented `BleLinkFrameCodec` / `BleLinkReassembler` (MTU-adaptive link sub-chunking down to MTU 23), `BleEphemeralPeerRegistry` (rotating 8-byte ephemeral IDs, 6-peer cap, 5 frames/sec/peer rate limit), `BleRawFrameEngine`, `AndroidBleRadioBridge` (fixed Service UUID `ScanFilter`, GATT server/client, MTU 517, non-fatal permission/radio handling), Kotest property tests, and `TC-01`..`TC-10` conformance tests via in-memory BLE radio pair harness.
  - **`B1.3` (Android permissions & connected-device foreground service — Android layer built & Robolectric-verified; real core wiring pending `A1.1` & physical phone runs):** Implemented `OmniMeshPermissions` (API 26–36) and `MeshForegroundService` (`connectedDevice` foreground service with offline `"Mesh running"` vs red colorized `"Internet mode ON"` / `"BRIDGING for others"` notification + one-tap `"Turn off"` action, hiding private content per `T-21`).
  - **`B1.4` (Full Contacts, QR, Requests/Block, Wipe & Red Internet Mode UI — Fake-service UI built & verified locally; final persistence/Nostr verification pending `A1.3` & `A1.4`):** Implemented animated Material 3 normal + high-contrast red alert `OmniMeshTheme` with haptics and red status/app bars, plain-language First-Use & Bridge Opt-In disclosure dialogs, optional 1-hour auto-off control, user-editable `wss://` Nostr relay list, static QR contact card rendering (`StaticQrGenerator` via `zxing-core`) + copy/paste import, 6×5 fingerprint verification dialog, `KEY_CHANGED` warning banner, Message Requests accept/block + Blocked list, and triple-tap app logo → cancellable 3-second `"Wiping... tap to cancel"` countdown → `"Device Wiped — Start Fresh"` flow.
  - **Local verification passed on `person-b/phase-1-independent` (2026-11-27, JDK 21.0.10, Android SDK 36):**
    - `ktlintCheck` across all 5 modules: **PASSED**
    - `detekt` across all 5 modules: **PASSED** (0 issues)
    - Unit, Kotest property, and Robolectric tests: **31/31 PASSED** (`:core:test` 8/8; `:transports:ble-mesh:testDebugUnitTest` 9/9 including Kotest MTU property tests + `TC-01`..`TC-10`; `:app-android:testDebugUnitTest` 12/12 including `FakeMessagingServiceTest` & Robolectric SDK 36 `MeshForegroundServiceRobolectricTest`; `:transports:internet-nostr:test` 1/1; `:simulator:test` 1/1)
    - `:app-android:assembleDebug`: **PASSED** (`app-android-debug.apk` built)
- **Pre-Gate Independent Phases 2–8 Scaffolds & UI (Person B, branch `person-b/phases-2-8-independent` — explicitly built ahead of phase gates at contributor's request for Person A's later review; Phase 0 remains ACTIVE and no later phase gates are marked passed):**
  - **Phase 2 (`:transports:sneakernet`, `:transports:qr-optical`, `:transports:nfc`):** SAF `.omb` file picker export/import adapter with magic/16 MiB pre-validation (`SneakernetStorageAdapter`), animated QR progress/resume + dropped-frame session controller (`AnimatedQrTransferController`), and `< 1 KB` NDEF contact exchange adapter with static QR fallback (`NfcContactExchangeAdapter`).
  - **Phase 3 (`:transports:wifi`, `app-ios/`):** Android Wi-Fi Direct/Aware capability detection, BLE-to-Wi-Fi upgrade & resumable chunk-bitmap tracker, image downscaling & large-transfer guard (`WifiUpgradeCoordinator`), plus native SwiftPM/SwiftUI starter package (`app-ios/Package.swift`, `OmniMeshModels.swift`, `OmniMeshRootView.swift`, `OmniMeshIOSCoreTests.swift` — awaiting macOS `swift test`).
  - **Phase 4 (`:transports:audio-ultrasonic`):** Experimental `<= 64 B` ultrasonic audio adapter with volume/noise calibration, retry budget, and `EXPERIMENTAL` labeling (`UltrasonicAudioAdapter`).
  - **Phase 5 (`:transports:lora-bridge`):** Meshtastic phone bridge controller with mandatory legal region gate (`IN_865`/`EU_868`/`US_915`/etc.), `<= 200 B` narrow-link packet cap, RSSI/SNR telemetry, and airtime duty-cycle warning (`MeshtasticBridgeAdapter`).
  - **Phase 6 (`:transports:radio-audio`):** Receive-first acoustic radio adapter requiring a licensed callsign + explicit authorization to transmit, strictly rejecting encrypted payloads, with separate Amber `"PUBLIC, not encrypted"` banner (`RadioPublicAudioAdapter`).
  - **Phase 7 (`SatelliteProfileController`):** OS (`TRANSPORT_SATELLITE` on API 35+) / manual slow-link profile disabling bridging and large transfers, setting `256 B` tiny-message cap & `90 s` timeout, and honoring global `InternetMode` opt-in.
  - **Phase 8 (`BatteryDutyCyclePolicy`, `TransportsHubScreen`, `OnboardingDialog`, release packaging):** Adaptive BLE duty-cycle tiers + `< 20%` unplugged bridge pause, unified `Pipes` tab UI with accessibility semantics & experimental/unaudited onboarding notice, R8 `proguard-rules.pro`, `.github/workflows/release-apk.yml` (release APK + SHA-256 checksums), and [release-checklist.md](../docs/release-checklist.md).
  - **Local verification passed on `person-b/phases-2-8-independent` (2026-11-27, JDK 21.0.10, Android SDK 36):**
    - `ktlintCheck` across all 12 Gradle modules: **PASSED**
    - `detekt` across all 12 Gradle modules: **PASSED** (0 issues)
    - Unit, Kotest property, and Robolectric tests across all 12 Gradle modules: **42/42 PASSED** (`:core` 8, `:app-android` 14, `:transports:ble-mesh` 9, `:transports:sneakernet` 2, `:transports:nfc` 2, `:transports:wifi` 2, `:transports:qr-optical` 1, `:transports:audio-ultrasonic` 1, `:transports:lora-bridge` 1, `:transports:radio-audio` 1, `:transports:internet-nostr` 1, `:simulator` 1)
    - `:app-android:assembleDebug`: **PASSED**
    - `:app-android:assembleRelease` (R8 minification, resource shrinking, `lintVitalRelease`): **PASSED**
    - *Pending external/hardware checks:* macOS `swift test` for `app-ios/`, physical phones (`B0.1`/`AB1.2`), LoRa/radio hardware field tests, Person A's core codecs & contracts, and independent Phase 8 security audit.

## Next Up & Handoffs

1. **Person B (immediate follow-up):**
   - Review/commit/push the `AB0.1` review update on `person-b/phase-0` (or share [phase-0-b-review-notes.md](../docs/phase-0-b-review-notes.md) with Person A) and sync `main` once Person A's PR merges.
   - Connect 2–3 physical Android phones across vendors/OS tiers (targeting API 26–30, API 31–33, and API 34+), install `app-android-debug.apk`, run the built-in `B0.1` BLE Feasibility Spike Probe, and fill in [ble-feasibility-spike.md](../docs/ble-feasibility-spike.md).
2. **Handoff to Person A (`AB0.1` fixes -> `AB0.2` freeze):**
   - Apply the 6 alignment fixes in [phase-0-b-review-notes.md](../docs/phase-0-b-review-notes.md) §1.3 and note Person B's approvals in §1.2 & §1.4 (`om1-bridge` separation, default seed Nostr relays, Room `2.8.5` + KSP + `SupportOpenHelperFactory`, JVM + instrumented test split).
   - Merge `person-a/phase-0-contracts` to `main` with green GitHub Actions CI.
3. **Both (`AB0.2` gate):**
   - Confirm `B0.1` physical findings (and regenerate vectors only if `CANONICAL_FRAG_PAYLOAD_BYTES` changes), record dual approval on all five contracts, confirm green CI, and activate **Phase 1**.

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
- **2026-11-27 (Person B session on `person-b/phase-0`):** Completed `B0.2` locally, prepared `B0.1` spike documentation + on-device probe (blocked on physical phones), and prepared Person B's `AB0.1`/`AB0.2` review notes.
- **2026-11-27 (Person B `AB0.1` review of Person A's `9e94ee9` on `person-b/phase-0`):** Independently verified Person A's golden vectors (`verify_vectors.py` PASSED) and full Gradle build of `9e94ee9` (20/20 tests, ktlint, detekt, debug APK PASSED). Recorded acceptance of all 7 `MessagingService` answers + 6 pre-freeze alignment catches for Person A in `docs/phase-0-b-review-notes.md`. Added shared pure-Kotlin `MessagingServiceContractRules` (with `GV-05` fingerprint normalization, `3,584`-byte chat cap, `omnimesh://c/v1/` URI, `wss://` relay validation) and aligned `BleSpikeConfig` / `docs/ble-feasibility-spike.md` to test `232 B` and `480 B` candidate wire frame sizes (`17/17` tests, ktlint, detekt, and `:app-android:assembleDebug` PASSED on `person-b/phase-0`). No push or merge performed.
