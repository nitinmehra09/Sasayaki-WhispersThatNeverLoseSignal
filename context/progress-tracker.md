# Progress Tracker

## Current Phase and Goal

**Phase 0 — Foundations and specification.** Person A owns core and data. Person B owns Android and radio. Start with [the role-specific checklist](../docs/build-plan.md#choose-your-role).

## Completed

- Created the six OmniMesh context documents using the project brief and the methodology ZIP's reading order.
- Recorded the team's answers to all 16 original planning questions. The [Markdown project brief](../docs/OmniMesh-Project-Doc.md) is now the source of truth in the repository.
- Replaced the proposed staffing options with the confirmed two-person split and documented ownership, dependencies, verification, and exit gates in the [build plan](../docs/build-plan.md).
- **A0.1 (Person A — Drafted & Vector-Verified, pending AB0.1/AB0.2 approval):**
  - Drafted [protocol-spec.md](../docs/protocol-spec.md) (32-byte big-endian binary header, forward-compat relay rules, bounds, 194-byte canonical signed bytes, per-message blinded `recipient_tag`, vetted libsodium 1.0.20 + HKDF-SHA256 + XChaCha20-Poly1305 composition, conditional LZ4 + discrete size buckets, canonical fragmentation & mutable-independent dedupe, dual-bound opaque relay retention vs. inner signed expiry, retry/backoff, signed receipts, Nostr daily rotating mailbox tags & immediate shutdown, and measurable abuse/DoS bounds).
  - Drafted [omnimesh.proto](../docs/proto/omnimesh.proto) (`InnerMessage`, `TextChatBody`, `DeliveryReceiptBody`, `ContactCard`).
  - Drafted [transport-contract.md](../docs/transport-contract.md) (`Transport`, `NostrTransportControl`, lifecycle state machine, and 11-case shared conformance suite `TC-01`..`TC-11`).
  - Generated and verified [phase0-golden-vectors.json](../docs/vectors/phase0-golden-vectors.json) with [verify_vectors.py](../docs/vectors/verify_vectors.py) (verified against `draft-irtf-cfrg-xchacha` Appendix A.2 & A.3.1 RFC vectors, raw LZ4 block round-trip, `GV-01`..`GV-05`, and `GV-06` negative/forward-compat cases `NEG-01`..`NEG-10`).
- **A0.2 (Person A — Drafted & Library-Verified, pending AB0.1/AB0.2 approval):**
  - Drafted [storage-and-keystore-contract.md](../docs/storage-and-keystore-contract.md) specifying `MessageStore`, `QueueStore`, `SeenCache`, `ContactStore`, `SettingsStore`, and `KeyStore`, plus save-before-send ACID transactions, monotonic idempotent retries, restart recovery for partial messages, direct `AndroidKeyStore` AES-256-GCM wrapping, crash-safe key-first panic wipe, and the pre-freeze library verification report.
  - Verified Android library support (`minSdk = 26`, Android 15+ 16 KB ELF page alignment): `net.zetetic:sqlcipher-android:4.20.0@aar`, `androidx.room:room-runtime:2.8.5` (or Room 3 `3.0.3`), direct `AndroidKeyStore` (avoiding deprecated `androidx.security:security-crypto`), `com.goterl:lazysodium-android:5.2.0` + `lazysodium-java:5.2.0`, `at.yawk.lz4:lz4-java:1.14.1` with `safeDecompressor()` (avoiding discontinued `org.lz4:lz4-java` / CVE-2025-12183), Square Wire for KMP Protobuf, and `secp256k1-kmp` for Nostr BIP-340.

## In Progress

- **Active branch (Person A):** `person-a/phase-0-contracts` (local; push/merge left to Person A).
- **AB0.1 (Joint — Person A contribution prepared, awaiting Person B):**
  - Drafted Person A's sections of [threat-model.md](../docs/threat-model.md) (trust boundaries, `T-01`..`T-16`, v1 non-goals, and measurable abuse/test bounds in [protocol-spec.md](../docs/protocol-spec.md) §9).
  - Blocked on Person B completing **B0.1** (physical BLE spike findings) and **B0.2** (`MessagingService` contract, minimal Android/Gradle skeleton, and CI setup), then pairing on **AB0.1**.
- **AB0.2 (Phase 0 Gate — Pending):** Requires dual approval of all five contracts (Wire format, `Transport`, `MessagingService`, Storage interfaces, `KeyStore`), recorded B0.1 BLE spike findings, and empty project passing CI. **Do not start Phase 1 until AB0.2 passes.**

## Open Items (`⚠ OPEN`)

- `⚠ OPEN` (**Phase 0 / AB0.1 — Owner: A & B**): Confirm `CANONICAL_FRAG_PAYLOAD_BYTES` (`448` B / `480` B frame vs. `200` B / `232` B frame) after Person B's **B0.1** physical phone BLE ATT MTU spike. Regenerate golden vectors if changed before **AB0.2**.
- `⚠ OPEN` (**Phase 0 / AB0.1 — Owner: A & B**): Confirm Nostr bridge reachability trade-off ([protocol-spec.md](../docs/protocol-spec.md) §8.2): keep BLE headers 100% per-message unlinkable (`om1-bridge` pool for Bridge↔Bridge) vs. adding a coarse daily routing hint for direct `Offline → BLE → Bridge → Nostr → Own-Message`.
- `⚠ OPEN` (**Phase 0 / AB0.1 — Owner: A & B**): Confirm Room `2.8.5` (`SupportOpenHelperFactory`) vs. Room 3 `3.0.3` (`SQLCipherDriver`), default seed Nostr relay list, and Android instrumented test strategy for Keystore/SQLCipher once **B0.2** Gradle skeleton is drafted.
- `⚠ OPEN` (**Phase 0 / B0.1, B0.2 — Owner: B**): Physical BLE spike findings on 2–3 real phones, `MessagingService` contract draft, minimal Android/Gradle skeleton, and passing GitHub Actions CI.

## Next Up

1. **Person A (manual Git step):** Review changes on `person-a/phase-0-contracts`, commit, push, and open a Phase 0 contract draft PR for Person B's review.
2. **Person B starts B0.1 and B0.2:** Run the physical-phone BLE spike, draft `MessagingService`, set up the minimal Android/Gradle skeleton + CI, and review A's drafts (`protocol-spec.md`, `omnimesh.proto`, `transport-contract.md`, `storage-and-keystore-contract.md`, `threat-model.md`, and golden vectors).
3. **Both complete AB0.1 and AB0.2:** Resolve the open items above, add B's BLE/Android threat sections to `threat-model.md`, verify both contributors can build and run the skeleton in CI, approve all five contracts, and only then advance to Phase 1 (**A1.1** / **B1.1**).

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
