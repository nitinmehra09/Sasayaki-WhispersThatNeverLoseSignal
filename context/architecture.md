# Architecture Context

## Authority

The [Markdown project brief](../docs/OmniMesh-Project-Doc.md) is the source of truth. If a PDF surfaces, reconcile it once into the Markdown source. The [two-person build plan](../docs/build-plan.md) defines how the team freezes contracts and integrates the modules.

## Stack

| Layer | Technology in the brief | Decision status |
| --- | --- | --- |
| Android | Kotlin, coroutines/Flow, Compose Material 3 | Minimum SDK 26. Target the latest stable SDK at implementation time. |
| Core | Pure Kotlin organized for Kotlin Multiplatform | Evaluate KMP reuse or Swift validated against shared vectors in Phase 3. |
| Local persistence | Room and SQLCipher in the app | Core owns the interfaces. Person A owns both sides of this boundary. |
| Identity and security | libsodium through a Kotlin wrapper, Ed25519, ephemeral X25519, XChaCha20-Poly1305 | Android Keystore AES wrapping protects app keys. Phase 0 specifies exact crypto construction. Noise is Phase 3. |
| Wire format and compression | Small binary header, encrypted Protobuf, LZ4 when smaller | Freeze exact byte layout and golden vectors in Phase 0. |
| BLE | Android BLE APIs, connected-device foreground service | Person B owns the Phase 0 real-phone spike and Phase 1 adapter. |
| Internet | Nostr with an editable relay list | Person A owns the adapter. A custom relay is a later option. |
| Testing and CI | JUnit, Kotest properties, Robolectric, simulator, shared transport conformance, GitHub Actions | Both contributors review tests and pass CI before merge. |

## System Boundaries

- **Android app** owns chat, contacts, settings, consent surfaces, the foreground service, permissions, and wiring. It consumes the core through `MessagingService` and hosts the Room/SQLCipher and Android Keystore implementations.
- **Core** owns identity and crypto rules, envelopes and fragmentation, routing policy, queue logic, acknowledgements, expiry, and dedupe. Its logic is portable across platforms.
- **Transports** send and receive raw frames. The common interface describes availability, maximum payload, estimated cost, send/receive, and lifecycle. The router owns transport selection.
- **Simulator** uses virtual transports with configurable loss and latency to exercise routing and forwarding.

The brief proposes separate `core/`, `transports/`, `app-android/`, `simulator/`, and `docs/` areas. It adds iOS and the later adapters in their assigned phases.

## Storage Model

- **Device identity** lives on the device. An Android Keystore AES key wraps the app's Ed25519 and X25519 key material. The random database key is also Keystore-wrapped.
- **Encrypted local database** implements core's `MessageStore`, `QueueStore`, `SeenCache`, and `ContactStore`. Persist contacts and verification, chat, queued messages and state, partial fragments, expiring seen state, and settings. Live peers and connections rebuild. Save to the queue before send and keep processing idempotent.
- **Panic wipe** deletes the wrapping key first, then the files. Android backups are disabled. Keep the implementation behind the approved `KeyStore` and storage contracts.

## Identity, Trust, and Access

- Identity is based on device-generated public keys. Phase 1 exchanges contact cards via static QR or copy/paste. Verified status follows fingerprint comparison. Warn on key changes and record key IDs for later rotation.
- Relays forward protected content. Internet relays and network observers can still see metadata such as IP address, timing, and which relay is contacted. BLE advertising uses rotating ephemeral IDs.
- The v1 threat model covers casual eavesdropping, tampering, and sender spoofing after contact verification. It excludes global traffic analysis, compromised devices, and unlocked device seizure.

## Protocol and Routing

- Relays read a small binary header with a one-byte version, flags, type, mutable TTL, a random 128-bit message ID, and fragment position/count. The encrypted Protobuf body contains the sender identity, recipient, timestamps, content, and signature. The signature covers the immutable message ID, sender, recipient, timestamps, and payload hash.
- Dedupe frames by `(msg_id, frag_index)`. Drop and flag conflicting fragment content. Track reassembly separately from delivered messages. Phase 0 freezes header, expiry, and bounded cache rules.
- Phase 1 uses controlled flooding. Start with seven hops, 24-hour default expiry, a nominal 4 KB message cap, and event-driven retries with backoff and jitter. Only a verified recipient-signed acknowledgement encrypted to the original sender confirms delivery.
- Off uses no internet sockets or subscriptions. On sends own messages and receives addressed messages. Explicit bridge opt-in also forwards others' traffic under rate, size, and battery limits. Disable closes sockets and subscriptions immediately and preserves queued work. Satellite-backed data uses the same internet policy.

## Invariants

1. Keep Android and iOS APIs outside `core/`. Keep transport adapters behind the common raw-frame interface.
2. Use vetted cryptography. Apply LZ4 only when smaller, then pad and encrypt. Keep sender identity and signature inside encrypted messages. Phase 6 has a separate receive-first, public signed-only mode, where the adapter rejects encrypted payloads.
3. Enforce expiry, hop limits, and dedupe. Preserve all distinct fragments needed to reassemble a message, and surface a completed message once.
4. Keep the local database encrypted and queued messages durable. Preserve queued messages for local delivery when internet mode turns off.
5. Enforce transport settings at the router. Internet is off by default. Disabling it closes sockets and subscriptions and immediately stops sends, receives, and relaying, including fragments.
6. Base confirmed delivery on an acknowledgement. Label sends with incomplete delivery evidence as unconfirmed.

The brief calls for an independent protocol and cryptography review before a serious release.

The architecture details come from §§3–10 of the [project brief](../docs/OmniMesh-Project-Doc.md).
