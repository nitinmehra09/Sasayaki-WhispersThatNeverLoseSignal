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
- **Person A local verification on merged skeleton (2026-11-27, JDK 21.0.6, Android SDK 36):**
  - `ktlintCheck` across all 5 modules: **PASSED**
  - `detekt` across all 5 modules: **PASSED**
  - Unit, Kotest property, and Robolectric tests: **20/20 PASSED** (`:core:test` 11/11 including `CorePurityTest` + `MessagingServiceContractTest` + new `ContractAlignmentTest`; `:app-android:testDebugUnitTest` 6/6 including Robolectric SDK 36; `:transports:ble-mesh:testDebugUnitTest` 1/1; `:transports:internet-nostr:test` 1/1; `:simulator:test` 1/1). *Windows note:* On Windows user profiles containing spaces (e.g., `C:\Users\Nitin Mehra`), Robolectric 4.16's native runtime URL-encodes the space in `~/.m2`; passing `-Duser.home=C:\Users\NITINM~1` (8.3 short path) to test tasks resolves it cleanly.
  - `:app-android:assembleDebug`: **PASSED** (`app-android-debug.apk` built)
  - `python docs/vectors/verify_vectors.py`: **PASSED**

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

1. **Person A (manual Git step):** Push `person-a/phase-0-contracts` and open a PR to `main` so remote GitHub Actions CI runs and Person B can review A's contracts, golden vectors, `:core` interfaces, and answers in [phase-0-a-review-notes.md](../docs/phase-0-a-review-notes.md).
2. **Person B (`B0.1` + `AB0.1` review):**
   - Run the physical 2–3 phone BLE feasibility spike and fill in [ble-feasibility-spike.md](../docs/ble-feasibility-spike.md).
   - Review Person A's `A0.1` / `A0.2` contracts, `:core` interfaces, golden vectors, `threat-model.md`, and the 7 answers in [phase-0-a-review-notes.md](../docs/phase-0-a-review-notes.md).
3. **Both (`AB0.1` and `AB0.2`):** Incorporate `B0.1` physical findings into `protocol-spec.md` / `threat-model.md` (updating `CANONICAL_FRAG_PAYLOAD_BYTES` + vectors if needed), record dual approval of all five contracts, confirm green GitHub Actions CI, and then activate **Phase 1** (**A1.1**/**A1.2** in parallel with **B1.1**/**B1.2**).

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
- **2026-11-27 (Person A session on `person-a/phase-0-contracts`):** Completed `A0.1` and `A0.2` drafts + golden vectors, merged `origin/main` into `person-a/phase-0-contracts`, aligned `Transport` / Storage / `KeyStore` pure-Kotlin interfaces in `:core` with B's `MessagingService`, answered B's 7 open questions in `docs/phase-0-a-review-notes.md`, integrated B's threat-model inputs, and verified all lint, detekt, 20/20 unit/property/Robolectric tests, debug APK assembly, and golden vectors locally on A's machine. Push and merge to `main` left to Person A.
