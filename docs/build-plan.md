# OmniMesh Two-Person Build Plan

The team starts at **Phase 0**. [OmniMesh-Project-Doc.md](OmniMesh-Project-Doc.md) is the source of truth. Track completed work and verification in the [progress tracker](../context/progress-tracker.md).

## Choose Your Role

| Role | Owns | Starts with |
| --- | --- | --- |
| **Person A — Core and data** | Platform-independent Kotlin core, crypto, protocol, simulator, storage contracts and Android Room/SQLCipher and Keystore implementations, Nostr | **A0.1** and **A0.2** |
| **Person B — Android and radio** | Android UI, app wiring, service and permissions, BLE, Internet Mode UI, real-phone validation | **B0.1** and **B0.2** |
| **Both** | Protocol and threat model, contract approval, security review, integration, and phase acceptance | Agree the initial handoff and work through **AB0.1** |

To start a coding session, say **“I am A, start building”** or **“I am B, start building.”** The [repository instructions](../AGENTS.md) restrict the session to ready tasks for the selected role in the active phase. Start with the lowest-numbered unfinished task whose dependencies are met. Prepare your own contribution to joint tasks and record the handoff. Start each later phase after the preceding phase's gate and a tracker update.

Person A owns the consistency rules and their Android storage implementation. Keep Android dependencies in `app-android/` even when A owns the code. Person B owns the UI, application lifecycle, permission handling, and wiring to A's service, storage, and adapters. The service and adapter contracts let each person check their own work.

## Phase 0 — Specify, Test BLE Feasibility, Set Up CI

Both people write and review `docs/protocol-spec.md` and `docs/threat-model.md`. The starting values in the source brief become exact, testable rules in the spec.

- [x] **A0.1 — Draft the protocol and transport contract.** Specify byte offsets, compatibility, bounds, canonical signed bytes, receiver key selection, and vetted libsodium composition, with Protobuf schema and golden vectors. Specify fragmentation and dedupe, retries, expiry, signed receipts, relay-visible fields, and Nostr event discovery and filtering. Resolve how opaque relays bound data retention while signed expiry stays inside ciphertext. Propose `Transport` lifecycle, frame sizing, send/receive behavior, and a conformance-test contract. *(Drafted in `docs/protocol-spec.md`, `docs/proto/omnimesh.proto`, `docs/transport-contract.md`, `:core` `com.omnimesh.core.transport`, and verified via `docs/vectors/phase0-golden-vectors.json` + `docs/vectors/verify_vectors.py`; pending `AB0.2` dual approval.)*
- [x] **A0.2 — Draft storage and key contracts.** Specify core `MessageStore`, `QueueStore`, `SeenCache`, `ContactStore`, and `KeyStore`. Define save-before-send, idempotent retries, restart behavior for partial messages, key wrapping, and key-first wipe. Verify the chosen libraries support the intended Android integration before freezing it. *(Drafted and library-verified in `docs/storage-and-keystore-contract.md` and `:core` `com.omnimesh.core.store` / `com.omnimesh.core.crypto`; pending `AB0.2` dual approval.)*
- [ ] **B0.1 — Run the BLE feasibility spike.** Start immediately on two or three real phones. Record device models and Android versions, permissions, advertising and scanning, two-way raw-frame exchange, and screen-off/background behavior. Capture observed limits and OEM battery restrictions. Reserve three physical phones across vendors for Phase 1 acceptance, aiming for one older supported version, one Android 12 or 13, and one Android 14 or newer. _(Pending physical phones — test matrix in `docs/ble-feasibility-spike.md` and on-device BLE probe in `app-android` are ready.)_
- [x] **B0.2 — Draft the app-facing contract and Android skeleton.** Define `MessagingService` commands, observable chat and delivery states, contact state, consent and bridge state, and panic-wipe requests. Set up the minimal Android/Gradle build and CI. The minimum SDK is 26, with the latest stable SDK targeted when set up. _(Draft contract in `docs/contracts/messaging-service.md` and `:core` `com.omnimesh.core.service`, multi-module Gradle 9.4.1 / AGP 9.2.1 / SDK 36 skeleton, and `.github/workflows/ci.yml` merged on `main`; contract freeze pending `AB0.2`.)_
- [ ] **AB0.1 — Pair on the spec and threat model.** After the drafts and spike findings, review trust boundaries, metadata exposure, sender identity in ciphertext, constrained relay behavior, contact changes, queue durability, and internet shutdown. Record measurable abuse and test bounds in the spec. Confirm both people can build and run the project. _(Both contributors' review notes prepared in `docs/phase-0-a-review-notes.md` and `docs/phase-0-b-review-notes.md`, integrated into `docs/threat-model.md`, `docs/protocol-spec.md`, and `docs/transport-contract.md`; awaiting `B0.1` physical phone results and joint final pairing.)_
- [ ] **AB0.2 — Freeze the contracts and pass the Phase 0 gate.** Both people approve the five contracts below. The spec, threat model, BLE spike findings, and golden vectors are available in the repo. The empty project builds and its configured checks pass in CI. See the [main branch build verification](../context/progress-tracker.md#main-branch-build-verification-2026-12-05) for current build evidence.

### Five Contracts That Require Both Approvals

| Contract | Minimum handoff |
| --- | --- |
| Wire format | Binary header, Protobuf schema, signing and encryption boundaries, fragment rules, versioning, documented limits, and golden test vectors |
| `Transport` | Opaque frame send/receive, max payload, availability, lifecycle, shutdown, and shared conformance checks |
| `MessagingService` | App commands and observable contacts, chat, consent, transport status, delivery, and wipe behavior sufficient for a fake and the real implementation |
| Storage interfaces | `MessageStore`, `QueueStore`, `SeenCache`, and `ContactStore`, with consistency, dedupe, expiry, and restart guarantees |
| `KeyStore` | Key creation, lookup, protection and deletion, including which wrapped material becomes inaccessible on wipe |

Shared contract changes require the other contributor's approval. Update the spec, vectors, fakes, and consumers together when the changed contract affects them.

## Phase 1 — First Half

Both tracks can start after **AB0.2**. Use the frozen contracts and shared fixtures for parallel work.

### Person A

- [x] **A1.1 — Build the core and in-memory storage.** Implement the envelope, approved crypto flow, conditional LZ4 compression, padding, fragmentation and reassembly, dedupe, bounded relay and queue logic, and signed receipts. Verify with golden vectors and unit/property tests for tampering, replay, drops, reordering, duplicate and conflicting fragments, and expiry. *(Implemented & locally verified on stacked branch `person-a/independent-phases-1-to-8` in `:core`; 24/24 `:core:test` including real libsodium `GV-01`..`GV-06`/`NEG-01`..`NEG-10`, Kotest UTF-8 property tests, and `CorePurityTest`. Subject to `AB0.2` freeze / `B0.1` MTU confirmation and `AB1.1` cross-review.)*
- [x] **A1.2 — Build the simulator and fake transport.** Add virtual nodes, controlled loss and latency, and the shared transport conformance suite. After **A1.1**, demonstrate multi-hop routing, save-before-send semantics in the fake store, retry behavior, and single delivery across multiple virtual routes. *(Implemented & locally verified on stacked branch `person-a/independent-phases-1-to-8` in `:simulator`; 7/7 `:simulator:test` passing `TC-01`..`TC-10`, A→B→C opaque relay + signed receipt, restart recovery, and dual-path BLE+internet dedupe.)*

### Person B

- [ ] **B1.1 — Build the minimal Android UI against a fake service.** Add the chat list, send box, status banner, and internet toggle. Make queued, sent, unconfirmed, and delivered states testable without BLE or relay credentials.
- [ ] **B1.2 — Build the BLE adapter against the frame harness.** Cover discovery, frame exchange, and lifecycle. Exercise the same transport conformance cases used for the fake. Repeat the agreed raw-frame checks on physical devices.

## Phase 1 — Second Half

### Person A

- [x] **A1.3 — Add durable storage and Android key wrapping.** After **A1.1**, implement the storage and key contracts in `app-android/` with Room, SQLCipher, and Android Keystore. Verify restart recovery, save-before-send, idempotent retries, persisted settings/verification/partial fragments, and Keystore-key deletion before file cleanup. *(Implemented & locally verified on stacked branch `person-a/independent-phases-1-to-8` in `app-android` `com.omnimesh.app.data.*`; Room 2.8.5 + SQLCipher 4.20.0 + direct `AndroidKeyStore` AES-256-GCM + `AndroidPanicWipeCoordinator`; 8/8 `:app-android:testDebugUnitTest` + debug APK passing. Physical-device StrongBox/TEE smoke pending `AB1.2`.)*
- [x] **A1.4 — Add Nostr.** After **A1.2**, implement the user-editable relay list, opaque frames and throwaway event signing, own-message and bridge modes, and immediate socket/subscription shutdown. Run conformance checks and verify that Off performs zero internet sends or receives, including queued fragments. *(Implemented & locally verified on stacked branch `person-a/independent-phases-1-to-8` in `:transports:internet-nostr`; NIP-01/NIP-40 + BIP-340 throwaway keys via `secp256k1-kmp`, `OFF` zero-I/O & immediate close verified against local MockWebServer WebSocket relay in `TC-01`..`TC-11`, plus Phase 7 slow-link profile; 3/3 `:transports:internet-nostr:test` passing.)*

### Person B

- [ ] **B1.3 — Wire the Android app and foreground service.** After **B1.1**, **B1.2**, and the core path from **A1.1**, wire the app to the real service, BLE adapter, and Android version-specific permissions. Verify connected-device service and notifications on physical phones. Use in-memory components until **A1.3** and **A1.4** are ready.
- [ ] **B1.4 — Finish chat, contacts, and Internet Mode.** Connect static QR and copy/paste contacts, fingerprint verification and key-change warnings, requests and block controls, wipe confirmation, the Material 3 red theme and banner, first-use disclosure, bridge status, and one-tap disable. Verify app-wide state and the final persistence and Nostr behavior with **A1.3** and **A1.4**.

### Both — Phase 1 Gate

- [ ] **AB1.1 — Integrate and cross-review.** After the A and B tasks above, run the same transport conformance tests against fake, BLE, and Nostr. Cross-review the crypto, key storage and wipe, and internet consent and shutdown changes. Confirm CI passes.
- [ ] **AB1.2 — Run the three-phone acceptance test.** B runs the real-phone test with A. Use airplane mode with Bluetooth enabled, keep the outer phones out of direct range, and show A → B → C relay. Also verify two-phone offline delivery, queue survival after restart, delivery once across BLE and internet, acknowledgement-based delivery status, and continued local delivery after internet opt-out. Record device models, OS versions, and outcomes.

The letters in **A → B → C** label the three phones, independently of the two contributor roles.

## Phases 2–8 — Ownership and Exit Gates

See [Phase Ownership in the project brief](OmniMesh-Project-Doc.md#phase-ownership) for A and B assignments and exit checks for every phase. Confirm the next phase's detailed task IDs, dependencies, and verification with both contributors as its preceding gate passes. Add that checklist here before starting the phase.

## Android UI preview

- [x] Verify the blue-and-white light appearance and black-and-silver dark appearance in preview `0.2.1-pre-gate`. Debug build, 32 Android tests, Kotlin style checks, and the Android 15 emulator upgrade and screen checks passed.

## Working Rules

- Use small pull requests. Both contributors can build and run the entire app. CI must pass before merge.
- Pair on the protocol spec, crypto, and storage. Cross-review crypto, key storage and wipe, and anything that touches internet consent or routing.
- Keep separate ownership for the core logic, Android implementations, and transport adapters. Coordinate shared contracts and Android app wiring when both people touch them.
- Hold a short weekly sync. Record completed tasks, verification evidence, handoffs, and any new decisions in the tracker.
