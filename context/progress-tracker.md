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
- **`A0.1` and `A0.2` (Person A — Not started):** Protocol spec (`docs/protocol-spec.md`), wire format/Protobuf/golden vectors, `Transport` contract + conformance spec, storage contracts (`MessageStore`, `QueueStore`, `SeenCache`, `ContactStore`), and `KeyStore` contract are pending Person A.
- **`AB0.1` and `AB0.2` (Joint — Partially prepared by B):** Person B prepared Android/BLE/UI/consent/wipe threat-model & spec inputs and contract handoff checklist in [phase-0-b-review-notes.md](../docs/phase-0-b-review-notes.md). Joint pairing, all five contract approvals, physical BLE spike evidence, golden vectors, and passing remote CI remain pending before Phase 1 can begin.

## Next Up & Handoffs

1. **Person B (immediate local/device follow-up):**
   - Review and push branch `person-b/phase-0` (and open a PR) to trigger and verify the remote GitHub Actions CI run.
   - Connect 2–3 physical Android phones across vendors/OS tiers (targeting API 26–30, API 31–33, and API 34+), install `app-android-debug.apk`, run the built-in `B0.1` BLE Feasibility Spike Probe, and fill in [ble-feasibility-spike.md](../docs/ble-feasibility-spike.md).
2. **Handoff to Person A (`A0.1`, `A0.2`, and `AB0.1` prep):**
   - Review Person B's `MessagingService` draft and open questions in [messaging-service.md](../docs/contracts/messaging-service.md) and [phase-0-b-review-notes.md](../docs/phase-0-b-review-notes.md).
   - Draft `A0.1` (`docs/protocol-spec.md`, wire format/Protobuf/golden vectors, `Transport` contract) and `A0.2` (storage & `KeyStore` contracts).
   - Confirm `./gradlew ktlintCheck detekt :core:test :simulator:test :transports:internet-nostr:test :transports:ble-mesh:testDebugUnitTest :app-android:testDebugUnitTest :app-android:assembleDebug` runs and passes on Person A's machine.
3. **Both (`AB0.1` and `AB0.2`):**
   - Pair on `docs/protocol-spec.md` and `docs/threat-model.md` incorporating `B0.1` physical phone findings.
   - Approve and freeze all five contracts (`Wire format`, `Transport`, `MessagingService`, `Storage interfaces`, `KeyStore`), confirm passing CI on GitHub, and then activate Phase 1.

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
- **2026-11-27 (Person B session on `person-b/phase-0`):** Completed `B0.2` locally, prepared `B0.1` spike documentation + on-device probe (blocked on physical phones), and prepared Person B's `AB0.1`/`AB0.2` review notes. No push or merge performed.
