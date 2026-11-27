# Progress Tracker

## Current Phase and Goal

**Phase 0 — Foundations and specification.** Person A owns core and data. Person B owns Android and radio. Start with [the role-specific checklist](../docs/build-plan.md#choose-your-role).

## Completed

- Created the six OmniMesh context documents using the project brief and the methodology ZIP's reading order.
- Recorded the team's answers to all 16 original planning questions. The [Markdown project brief](../docs/OmniMesh-Project-Doc.md) is now the source of truth in the repository.
- Replaced the proposed staffing options with the confirmed two-person split and documented ownership, dependencies, verification, and exit gates in the [build plan](../docs/build-plan.md).

## In Progress

The Phase 0 work is ready to begin. The protocol spec, threat model, five contract approvals, golden vectors, physical BLE spike, and empty build/CI checks are pending. Phase 1 implementation and device acceptance have no recorded results.

## Next Up

1. **A starts A0.1 and A0.2.** Draft protocol, transport, storage, and key contracts.
2. **B starts B0.1 and B0.2.** Run the BLE spike on real phones and draft the app-facing contract and Android build skeleton.
3. **Both complete AB0.1 and AB0.2.** Pair on the protocol spec and threat model, approve the contracts, and verify the Phase 0 gate.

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
