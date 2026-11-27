# OmniMesh — Multi-Transport Offline Messenger

> **Working title:** OmniMesh (rename freely)
> **Doc version:** 0.2 — 27 Nov 2026
> **Authority:** This Markdown document is the repository's source of truth. See the [two-person build plan](build-plan.md) for ownership, dependencies, and phase gates.
> **Inspired by:** [Bitchat](https://github.com/permissionlesstech/bitchat) (Bluetooth mesh + Nostr messenger by Jack Dorsey)
> **One-line pitch:** A chat app that delivers a message *by any means available* — internet, Bluetooth, WiFi, QR codes, NFC, sound, USB sticks, LoRa radios, shortwave, even satellite — and keeps trying until it gets through.

---

## 1. Vision

Normal messengers (WhatsApp, Telegram) have exactly one path: your phone → the internet → a server → your friend. When that path breaks (disaster, shutdown, festival crowd, remote trek, censorship), the app is dead.

**OmniMesh treats every communication channel as a replaceable "pipe."**
The app does not care *how* bytes travel. It cares that the message is encrypted, signed, deduplicated, and eventually delivered.

**Real-life example:** after a flood, towers are down. You type "We are safe at the school." The app:

1. If you've enabled the optional internet bridge, tries it → fails (towers are down).
2. Sends over Bluetooth to phones nearby → a neighbor's phone picks it up and relays it.
3. A neighbor with a LoRa radio forwards it 5 km across town.
4. Meanwhile, if nothing else works, you can show an animated QR code or copy the message onto a USB stick, and someone walks it to the next place with signal.

The message is the same in every case. Only the pipe changes.

---

## 2. Goals and Non-Goals

### Goals
- **Delivery over speed:** "works eventually" beats "works instantly."
- **No accounts, no phone numbers, no central server required.**
- **Internet is opt-in:** the user decides whether messages may hop over the internet. The app explains the trade-off: much wider reach, but more metadata exposure (see Section 7.3a). It is a single global setting, and while it is on the whole UI switches to a red alert theme (see Section 7.3b).
- **End-to-end encryption independent of the transport.**
- **Pluggable transports:** adding a new channel = writing one adapter.
- **Phased delivery:** a useful app (Bluetooth + internet) ships first; exotic channels come later.
- **Hardware is optional and comes last.**

### Non-Goals (at least for v1)
- Voice/video calls.
- Giant file transfer over slow channels (large files only travel over fast pipes like WiFi/internet).
- Replacing mainstream messengers for everyday chat.
- Anonymity guarantees against a global adversary (see Threat Model).

---

## 3. Core Concept: Delay-Tolerant, Multi-Transport Messaging

Two ideas power the whole project:

1. **Transport abstraction:** every channel implements the same small interface.
2. **Delay-tolerant networking (DTN):** a message may wait in a queue for hours or days until some pipe becomes available. Think of it as a postal system, not a phone call. (The design is loosely inspired by the DTN Bundle Protocol, RFC 9171.)

### How a message flows

```mermaid
flowchart LR
  A[Sender types message] --> B[Sign inner message, compress if smaller, pad, and encrypt]
  B --> C[Wrap in envelope + fragment if needed]
  C --> D[(Store-and-forward queue)]
  D --> E{Router: which pipes are available?}
  E --> F1[Internet]
  E --> F2[Bluetooth mesh]
  E --> F3[WiFi]
  E --> F4[Animated QR / audio]
  E --> F5[USB / SD bundle]
  E --> F6[LoRa]
  F1 & F2 & F3 & F4 & F5 & F6 --> G[Relay phones forward with TTL + dedupe]
  G --> H[Recipient reassembles, decrypts, and verifies]
```

---

## 4. Transport Catalog

| # | Transport | Needs extra hardware? | Realistic speed / range | Role in the app | Phase |
|---|-----------|----------------------|-------------------------|-----------------|-------|
| 1 | **Internet** (Nostr relays first) | No | Fast, global | **Optional (opt-in, off by default)** long-distance path; also carries satellite data when the phone has it | 1 |
| 2 | **Bluetooth LE mesh** | No | Slow (tens–hundreds of kbps), tens of meters per hop | Main offline path; multi-hop relay | 1 |
| 3 | **Sneakernet** (USB / SD / file export) | OTG cable or SD reader | Huge capacity, human speed | Carry encrypted bundles physically | 2 |
| 4 | **Animated QR / optical screen** | No (screen + camera) | A few hundred bytes to a few KB per second | Screen-to-camera transfer between two phones | 2 |
| 5 | **NFC** | NFC tags first | Tiny payloads, a few cm | Contact/key exchange under 1 KB, with static QR fallback | 2 |
| 6 | **WiFi** (Wi-Fi Direct / Wi-Fi Aware / local network) | No | Mbps, ~50–100 m | Fast local transfer, images, big bundles | 3 |
| 7 | **Ultrasonic audio hop** | No (speaker + mic) | Tens of bytes per second, a few meters | Experimental "air-gapped" short messages | 4 |
| 8 | **LoRa / Meshtastic** | **Yes** — LoRa radio module | ~200-byte packets, km range, very slow | Long-range off-grid mesh | 5 |
| 9 | **FM/AM/shortwave (acoustic coupling)** | **Yes** — a radio (+ licence to transmit) | Tens–hundreds of bits per second | Very long range / broadcast receive | 6 |
| 10 | **Satellite direct-to-cell (NTN)** | Compatible phone/plan | Limited, carrier/partner dependent | Treated as another internet path | 7 |

> **Phases 1–4 are software-only. Phases 5–7 involve hardware or partner access.**

### Notes on tricky transports

- **NFC:** payloads are tiny and iPhone phone-to-phone NFC is very limited. Use it mainly to exchange public keys / contact cards when two people meet. Always provide a QR fallback.
- **Ultrasonic:** phone speakers and mics roll off at high frequencies, so reliability varies a lot by device and noise. Open-source libraries such as `ggwave` (data over sound) are a good starting point. Treat this as experimental.
- **LoRa:** a phone has no LoRa radio. You pair the phone with a small LoRa board (e.g., a Meshtastic-compatible ESP32 device) over Bluetooth or USB. Meshtastic's protobuf definitions are open, so the phone app can act as a bridge.
- **FM/AM/shortwave:** the "acoustic coupling" idea means audio tones from the phone speaker go into a radio's mic input (transmit) and radio speaker audio is decoded by the phone mic (receive). Receiving is easy and legal in most places; **transmitting generally requires an amateur-radio licence**, and **encrypting traffic on amateur bands is usually prohibited** (see Section 9).
- **Satellite:** at the time of writing I could not confirm an open third-party API for direct-to-cell messaging. Satellite text features seen on phones are tied to specific OEM/carrier partnerships. The practical plan is: *if the phone has satellite data, the Internet transport just works over it.* Re-check the landscape when you reach Phase 7.

---

## 5. System Architecture

```mermaid
flowchart TB
  UI[UI layer: chat, contacts, transport status, settings]
  subgraph Core[Core engine — transport independent]
    ID[Identity and key manager]
    CR[Crypto: encrypt, sign, verify]
    EN[Envelope builder + fragmentation]
    RT[Router and policy engine]
    ST[(Store-and-forward DB)]
    DD[Dedupe + TTL guard]
  end
  subgraph TA[Transport adapters]
    T1[Internet]
    T2[Bluetooth LE]
    T3[WiFi]
    T4[QR / NFC]
    T5[Audio]
    T6[Sneakernet]
    T7[LoRa bridge]
    T8[Radio audio]
  end
  UI --> Core
  Core --> TA
```

### Layer responsibilities

| Layer | Responsibility |
|-------|----------------|
| **UI** | Chat screens, contact list, QR scan/show, transport status dashboard |
| **Identity** | Generates and stores a long-term key pair on the device. No phone numbers or emails |
| **Crypto** | End-to-end encryption + signatures, independent of transport |
| **Envelope** | Standard packet format, fragmentation/reassembly |
| **Router** | Chooses which transports to use, when to retry, when to give up |
| **Store-and-forward** | Persistent queue so messages survive app restarts and long outages |
| **Dedupe + TTL** | Prevents loops and duplicates when a message arrives via several paths |
| **Transport adapters** | Thin plug-ins that send/receive raw bytes over one channel |

### Transport interface (language-neutral sketch)

```text
interface Transport {
  id: String                      // "ble", "internet", "lora", ...
  isAvailable(): Boolean          // can we use it right now?
  maxPayloadBytes(): Int          // fragmentation limit for this pipe
  estimatedCost(): Cost           // speed, battery, privacy, monetary
  send(frame: Bytes, peer?: PeerId): Result
  onReceive(callback: (frame: Bytes, from: PeerId?) -> Unit)
  start() / stop()
}
```

Every new channel (even a weird one like ultrasonic) only has to implement this.

---

## 6. Protocol Design

### 6.1 Message envelope

| Layer | Fields and rules |
| --- | --- |
| Relay-readable binary header | Target about 30 bytes. Include a one-byte protocol version, flags, type, mutable TTL, a random 128-bit message ID, and fragment index and total. Relays forward a newer version only if they can parse its header safely. |
| Encrypted Protobuf body | Contains sender identity, recipient, timestamps, content, and the Ed25519 signature. Relays read only the header and treat the encrypted body as opaque. |
| Signature scope | Covers message ID, sender, recipient, creation time, expiry time, and payload hash. TTL and hop metadata are mutable and excluded. |

Phase 1 uses a nominal 4 KB message limit. Phase 0 freezes the exact offsets and limits, canonical signed bytes and hash input, recipient lookup and key selection, compatibility and rejection rules, and golden vectors. The sender identity and signature stay inside the ciphertext.

### 6.2 Fragmentation
Small pipes (LoRa, audio, QR) can only carry a few hundred bytes. Split large payloads into fragments, send them independently, and reassemble at the destination. Fragments can even travel over *different* transports.

### 6.3 Deduplication and loop prevention
Relays dedupe using `(msg_id, frag_index)`. Drop and flag conflicting fragment content for the same key. Compare fragment content independently of relay-mutable header fields. A recipient stores fragments and a receipt bitmap per message ID, then uses a delivered-message marker to drop late fragments after successful verification and delivery. Start with about eight incomplete messages per neighbor and a ten-minute reassembly timeout. Keep the seen cache bounded and expire entries. Phase 0 specifies cache expiry and pruning for relays that can only see the header.

### 6.4 Routing strategies (start simple, evolve)
1. **Controlled flooding** (Phase 1): forward to eligible nearby peers, limited by TTL and dedupe. Start at seven hops and a 24-hour default message expiry. Phase 2 sneakernet uses a seven-day hard cap as its starting bound. LoRa may use a lower hop limit.
2. **Spray-and-wait / PRoPHET-style DTN routing** (later): send limited copies and favor carriers more likely to meet the destination. Reduces battery and network load.
3. **Policy-based multi-path:** urgent messages go out on several transports at once; low-priority ones wait for the cheapest pipe. The router only uses transports the user has enabled, and the internet is never used unless the user opted in.

Persist outbound messages before sending. Retry on events such as a new peer or available transport, with backoff and jitter as a backstop until expiry. Retries are idempotent.

### 6.5 Compression
Use LZ4 only when it shrinks the payload, then pad to size buckets before encryption. Reserve compression signaling for a later codec such as zstd. Phase 0 specifies the exact bucket, compressed-size, and decoded-size bounds.

### 6.6 Acknowledgements
Delivery receipts are signed by the recipient and encrypted to the original sender. They can travel back over an enabled route. The sender shows confirmed delivery only after verifying the receipt. Show queued, sent on a transport, and delivered states, including “Sent, unconfirmed” when a send lacks a verified receipt.

### 6.7 Fountain codes for QR streams
For animated QR, don't send frames in strict order. Use a **fountain/rateless code** (LT/Raptor-style) so the receiver can reconstruct the data from *any* sufficient set of frames, even if the camera misses some.

---

## 7. Security and Privacy

### 7.1 Identity
- Generate long-term **Ed25519** signing and **X25519** agreement keys on the device. Protect them with an AES wrapping key held by Android Keystore. Use a random database key protected by a Keystore wrapping key.
- Phase 1 uses a static QR contact card with the two 32-byte public keys and a name, with key copy/paste and a short fingerprint comparison path. Mark contacts Unverified or Verified and warn when a contact key changes. Reserve key IDs for later rotation. Phase 2 adds NFC contact exchange and animated QR transfer.

### 7.2 Encryption design
Store-and-forward breaks the assumption of live handshakes, because sender and recipient may never be online together.

| Situation | Approach |
|-----------|----------|
| Phase 1 offline and delayed delivery | libsodium through a Kotlin wrapper, with ephemeral X25519, XChaCha20-Poly1305, and Ed25519. Phase 0 specifies the vetted library construction, key derivation, nonce handling, validation, and vectors. |
| Phase 3 live direct links | Add Noise sessions for live links and retain the delayed envelope path. |
| Later hardening | Key rotation in Phase 8. Ratchet-style forward secrecy follows later. |

**Rule: use reviewed cryptographic implementations.** Keep library integration and protocol composition subject to joint review.

### 7.3 Metadata and privacy
- Rotate ephemeral IDs for Bluetooth advertising every few minutes.
- No central user directory.
- Room with SQLCipher provides encrypted Android storage behind interfaces defined in the portable core. Persist keys, contacts and verification state, outbound queue state, partial reassembly, chat history, the expiring seen cache, and settings. Live BLE connections and the peer table rebuild on restart.
- Panic wipe starts with a triple-tap on the app logo and a cancellable three-second countdown. Delete the Keystore wrapping key first, then remove the affected files. Disable Android app backups.

### 7.3a Internet transport is opt-in (design decision)

Normal chat is end-to-end encrypted. The later signed-only amateur-radio mode is a separate public mode. Internet relays and observers can see metadata such as IP address, timing, and which relay is contacted. Internet is **off by default**, and the user chooses.

| Setting | What it does | Trade-off |
|---------|--------------|-----------|
| **Offline only (default)** | Internet sockets and subscriptions stay closed. Only enabled local routes are eligible. | Reach depends on local paths. |
| **Internet: send my messages** | Sends my messages and receives messages addressed to me. | Long-distance reach with IP and timing exposure. |
| **Internet: act as a bridge** | My phone also carries *other people's* messages onto and off the internet | Extends the whole mesh across cities or countries; exposes my IP and uses my data and battery |

**Rules:**
- The first time a user enables it, show a plain-language screen: what they gain ("your message can travel across cities or countries") and what they expose (IP address, timing, which relay).
- Use one global internet control in Settings with a quick toggle. Bridge requires explicit opt-in and applies rate, size, and battery limits. Keep consent global.
- While internet mode is on, the UI switches to a red alert theme (Section 7.3b), and every message sent that way carries an internet icon in the chat history.
- The router must refuse internet work when it is disabled, including relayed messages and fragments. Close internet sockets and subscriptions immediately on disable.
- Phase 1 uses small Nostr events that wrap opaque encrypted frames. Sign each event with a throwaway Nostr key separate from the app identity and let the user edit the relay list. Phase 0 defines how a recipient can find its events under the agreed privacy model.
- Optional privacy hardening: connect through Tor or a user-chosen proxy/VPN, let the user pick relays, rotate ephemeral keys, and pad messages to fixed sizes.

### 7.3b Internet Mode alert UI (red theme)

The user should never be unsure whether they are on the internet. When internet mode is on, the **whole app changes look**, so the state is obvious at a glance.

| Element | Offline mode (normal) | Internet mode (alert) |
|---------|-----------------------|-----------------------|
| **Background / theme** | Normal theme | **Red background / red-tinted theme** on every screen |
| **Top banner (always visible)** | Transport status, e.g., "Bluetooth mesh: 4 peers" | "INTERNET MODE ON: messages may travel over the internet" |
| **Status bar / app bar** | Normal color | Red |
| **Persistent notification (Android)** | "Mesh running" | Red-styled "Internet mode ON" with a one-tap "Turn off" action |
| **Chat history** | Transport icon per message | Internet icon on every message sent or received this way |
| **Switching on or off** | n/a | Short haptic buzz plus a quick animated change, so the switch is noticeable |

**Behavior rules:**
- **First time only:** a full explanation screen with the benefit ("reach people across cities or countries") and the cost (IP address and timing visible to relays). After that, turning it on is one tap, and the red UI itself is the constant reminder.
- **Don't rely on color alone:** keep the banner text and icon too, for color-blind users and for screenshots. Check text contrast on red (WCAG) and make a dark-mode variant.
- **Instant stop:** turning internet mode off stops internet sending, receiving, and relaying and closes connections and subscriptions. Queued messages can still use local paths. Show “Waiting: internet mode is off” when a pending message has no eligible local route.
- **Bridge mode:** if "act as a bridge" is on, the banner also says "BRIDGING for others" so the user knows their phone is carrying other people's traffic.
- **Optional idea:** an auto-off timer ("turn internet mode off after 1 hour") so it is not left on by accident.

### 7.4 Threat model (v1)
| Protected against | Not protected against (v1) |
|-------------------|----------------------------|
| Casual eavesdroppers on normal encrypted routes | A global passive adversary doing traffic analysis |
| Message tampering (signatures) | Compromised/rooted phone |
| Spoofed senders (after key verification) | Physical device seizure with unlocked phone |
| Relay nodes reading encrypted chat content | Relay nodes seeing *that* a message passed through |

### 7.5 Abuse and spam
The MVP limits traffic per neighbor and transport because relay nodes cannot verify the encrypted sender identity. Start with a nominal 4 KB message cap and approximately ten messages per minute per neighbor with a burst of twenty. Bound relayed fragments per second, incomplete messages, and seen-cache growth. Put unknown senders in requests and support blocking. Proof-of-work is a possible later addition.

### 7.6 Independent review
Before any serious release, get the protocol and crypto reviewed by people outside the project. Bitchat itself noted early on that it had not had an external security review, so be careful about marketing this as "secure for high-risk use."

---

## 8. Tech Stack

### 8.1 Platform decision
**Start Android-first.** Android exposes the most low-level hardware APIs (BLE, Wi-Fi Aware/Direct, NFC card emulation, USB host/OTG, raw audio) and has fewer background restrictions than iOS. Design the core so it can be shared with iOS later.

### 8.2 Recommended stack

| Area | Choice | Why |
|------|--------|-----|
| **Language (app)** | Kotlin | Native Android, great coroutine support for async transports |
| **UI** | Jetpack Compose | Modern, fast to build |
| **Core** | Platform-independent Kotlin organized for Kotlin Multiplatform | Phase 3 can use KMP or a Swift implementation verified with shared golden vectors. |
| **iOS (later)** | Swift + SwiftUI, CoreBluetooth, MultipeerConnectivity, Core NFC | Native; Bitchat itself is native Swift |
| **Local storage** | SQLite via Room + SQLCipher | Persistent queue, encrypted at rest |
| **Serialization** | Protocol Buffers inside a versioned binary envelope | Frozen schema and golden vectors |
| **Crypto** | libsodium Kotlin wrapper for Phase 1, Noise in Phase 3 | Reviewed implementations |
| **Compression** | LZ4 in Phase 1, with later codec signaling | Apply when it reduces size. |
| **Bluetooth** | Android BLE APIs and a connected-device foreground service | Real-phone checks across Android versions |
| **WiFi** | Wi-Fi Direct / Wi-Fi Aware (Android), MultipeerConnectivity (iOS), local-network sockets | Fast local links. Check current iOS Wi-Fi Aware support |
| **QR** | ZXing or ML Kit scanning + CameraX; fountain-code library | Animated QR streams |
| **NFC** | Android NFC (NDEF / HCE) | Key exchange |
| **Audio** | `ggwave` (or similar) | Data-over-sound |
| **Internet transport** | Nostr in Phase 1 | User-editable relay list. A custom relay is a later option. |
| **LoRa bridge** | Meshtastic protobuf API over BLE/USB; ESP32 LoRa boards | Phases 5+ |
| **Testing** | JUnit, Kotest properties, Robolectric, simulator, and shared transport conformance tests | Protocol checks plus physical BLE runs |
| **Tooling and CI** | Gradle Kotlin DSL, version catalogs, coroutines/Flow, ktlint, detekt, GitHub Actions | Build, lint, and test before merge |

Use Compose Material 3 with the red internet color scheme selected at the app root. Set Android `minSdk = 26` and target the latest stable SDK at implementation time. Handle Bluetooth permissions by Android version and verify background behavior on three physical phones from different vendors. Aim for one older supported Android release, one Android 12 or 13 phone, and one Android 14 or newer phone.

### 8.3 Why not Flutter / React Native?
They are fine for chat UIs, but this project depends on low-level radio, audio, NFC and USB APIs with tight background behavior. Native code (Kotlin/Swift) avoids a lot of plugin pain.

### 8.4 Suggested repository layout

```text
omnimesh/
├─ core/                 # protocol, crypto, routing, storage (pure logic, no Android APIs)
│  ├─ envelope/
│  ├─ crypto/
│  ├─ routing/
│  └─ store/             # storage interfaces and queue rules
├─ transports/
│  ├─ internet-nostr/
│  ├─ ble-mesh/
│  ├─ wifi/
│  ├─ qr-optical/
│  ├─ nfc/
│  ├─ audio-ultrasonic/
│  ├─ sneakernet/
│  ├─ lora-bridge/       # later (hardware)
│  └─ radio-audio/       # later (hardware)
├─ app-android/          # UI, services, Room/SQLCipher, Android Keystore
├─ app-ios/              # later
├─ simulator/            # virtual transports to test routing without devices
├─ docs/
│  ├─ protocol-spec.md
│  └─ threat-model.md
└─ README.md
```

**Key rule:** `core/` must never import Android/iOS APIs. That keeps it testable and portable.

---

## 9. Legal, Regulatory and Safety Notes

> Not legal advice — check the rules for your country.

- **LoRa:** frequency bands, power limits and duty cycles differ by country (for example, India permits a delicensed band around 865–867 MHz; verify current rules before buying/using hardware).
- **Amateur / shortwave radio:** transmitting usually needs a licence. Many jurisdictions **prohibit encrypting** amateur-band traffic. On such bands, use signatures (authenticity) instead of encryption, or keep it receive-only.
- **FM/AM broadcast:** do not transmit on broadcast bands without authorization. Receiving is generally fine.
- **Satellite:** services are tied to carrier/partner terms.
- **App-store policies:** apps that relay data, use background Bluetooth, or handle encryption may face review and export-compliance questions.
- **Responsible marketing:** don't claim the app is "safe for activists/protesters" unless it has had a real independent security audit.

---

## 10. Roadmap — Phased Plan

The plan is split into **Part A (software-only)** and **Part B (hardware/partner-dependent)**. Effort estimates are rough, for one developer working part-time; adjust to your pace.

### Starting a Role-Based Build Session

Start Codex in the OmniMesh checkout on your contributor branch. Say **“I am A, start building”** for the core and data work, or **“I am B, start building”** for Android and BLE work. The letters in **Part A** and **Part B** label roadmap sections. Both contributors have work in both parts.

The [repository instructions](../AGENTS.md) tell Codex to read the [build plan](build-plan.md) and [progress tracker](../context/progress-tracker.md), then work through the selected role's ready tasks in the active phase. A tasks belong to A, B tasks belong to B, and AB tasks are joint. A dependency on the other person calls for a handoff. Move to the next phase after the current phase's exit checks pass and the tracker records the next phase as active.

### Phase Ownership

The [build plan](build-plan.md) contains task IDs, dependencies, and verification steps for Phases 0–1. The Phase 2–8 assignments below extend the same role split. Confirm their detailed tasks at the preceding phase's exit.

| Phase | Person A — Core and data | Person B — Android and radio | Shared exit evidence |
| --- | --- | --- | --- |
| **0 — Foundations** | Draft protocol, transport, storage, and key contracts. Define golden vectors. | Run the early real-phone BLE spike. Draft `MessagingService` and prepare the Android skeleton and CI. | Protocol spec and threat model, both approvals on five contracts, spike findings, and empty build passing CI. |
| **1 — MVP** | Core, simulator, and in-memory storage first. Then add Room/SQLCipher, key wrapping, and Nostr. | BLE raw-frame harness and fake-service UI first. Then wire the app, foreground service, permissions, and red Internet Mode. | Shared conformance suite, security cross-review, and three-phone offline relay with restart, dedupe, receipt, and internet opt-out checks. |
| **2 — Bundles, animated QR, NFC** | Define the signed `.omb` container for encrypted envelopes, import validation, dedupe, fountain coding, and simulator fixtures. | Build file-picker import/export, QR scan/show with progress and resume, and NFC tag contact exchange with static QR fallback. | A → USB → C → B with no radio link. Recover a 2 KB QR transfer after dropped frames and verify a contact exchange. |
| **3 — Wi-Fi, larger transfers, iOS** | Implement resumable chunks and manifests, smarter routing, and reviewed Noise integration. Provide golden vectors and lead the core-sharing evaluation. | Integrate Android Wi-Fi upgrade and transfer UI, verify device behavior, and take the iOS app track with shared fixtures. | An image transfers over Wi-Fi, Android and iOS exchange BLE text, and both approve protocol v1 after parser/reassembly checks and disclosure docs. |
| **4 — Experimental audio** | Define and test the tiny-payload and compact-frame format for fingerprints and pings. | Integrate the audio library, tune the adapter, and add the experimental UI and physical tests. | Two phone models reliably exchange a roughly 50-byte payload in the documented quiet-room test. |
| **5 — LoRa** | Adapt fragmentation, bounded routing, and end-to-end protection for the narrow link. | Own the Meshtastic device bridge, pairing and airtime UI, and field tests. | An encrypted message travels at least 1 km over LoRa. Also verify a mixed BLE–LoRa–BLE route and region settings. |
| **6 — Radio audio** | Specify and verify the separate signed-only public message format and policy boundary. | Integrate receive-first audio and the amber public-mode UI. Handle transmit gating if authorized. | A short signed message is received and verified, and public mode rejects encrypted payloads. |
| **7 — Satellite-backed internet** | Own the Nostr slow-link profile, including smaller messages, longer timeouts, and disabled bridge and large transfers. | Add OS or manual profile selection and exercise the app on a constrained connection. | Satellite-backed or throttled internet stays within the slow-link policy and honors global opt-in. |
| **8 — Hardening and release** | Implement key rotation, maintain protocol versioning, and lead crypto review remediation. | Lead device and battery tests, accessibility, onboarding, and release packaging. | Complete independent review before serious release. Release in stages from CI debug builds to signed GitHub APKs, F-Droid, and Google Play, with TestFlight later for iOS. |

```mermaid
flowchart LR
  P0[Phase 0\nSpec] --> P1[Phase 1\nCore + Internet + BLE]
  P1 --> P2[Phase 2\nSneakernet + QR + NFC]
  P2 --> P3[Phase 3\nWiFi + files + iOS start]
  P3 --> P4[Phase 4\nUltrasonic audio]
  P4 --> P5[Phase 5\nLoRa / Meshtastic - hardware]
  P5 --> P6[Phase 6\nRadio audio - hardware]
  P6 --> P7[Phase 7\nSatellite path]
  P7 --> P8[Phase 8\nHardening + release]
```

---

### PART A — Software only

#### Phase 0 — Foundations and Specification (≈ 1–2 weeks)
**Goal:** know exactly what you're building before writing transport code.

- Write `protocol-spec.md` and `threat-model.md` together. Both contributors approve the wire format with Protobuf and golden vectors, `Transport`, `MessagingService`, storage interfaces, and `KeyStore`.
- Set up repo, CI, code style, module structure.
- Study Bitchat's whitepaper and code, plus Meshtastic's protobuf docs.
- Person B runs an early BLE feasibility spike on two or three real phones. Record discovery, frame exchange, permissions, and observed lifecycle limits.

**Done when:** the spec and threat model are written, both contributors approve the contracts, the BLE spike findings are recorded, and the empty project builds in CI.

---

#### Phase 1 — Core Engine + Internet + Bluetooth Mesh (≈ 4–8 weeks) — **MVP**
**Goal:** a working offline + online chat between real phones.

**Build:**
- Identity generation and key storage.
- Envelope, serialization, compression.
- End-to-end encryption and signatures.
- Save-before-send, restart-safe store-and-forward queue (Room + SQLCipher), plus Android Keystore key wrapping.
- Dedupe cache and TTL.
- `Transport` interface.
- **Nostr internet transport**, **off by default**, with own-message and bridge modes, opt-in copy, editable relays, and immediate shutdown.
- **Bluetooth LE mesh transport** (advertise + scan + GATT, multi-hop relay with controlled flooding).
- Basic UI: contacts with static QR and fingerprint verification, chat, requests and blocking, transport status, panic wipe, and the **red Internet Mode alert theme** with its global toggle.
- **Simulator** for routing logic (virtual nodes, fake links, packet loss).

**Test scenarios:**
- Two phones, no internet → message arrives via Bluetooth.
- Three phones in a line (A–B–C, A and C out of range) → message hops via B.
- Message queued while recipient is away, delivered when they return.
- Same message arriving via internet *and* Bluetooth shows up once.

**Done when:** both contributors can demo A→B→C relay on three real phones with airplane mode on and a message surviving an app restart. Fake, BLE, and Nostr adapters pass the shared transport conformance suite. The build plan defines the parallel order and final acceptance checks.

---

#### Phase 2 — "Zero-Radio" Transports: Sneakernet, Animated QR, NFC (≈ 3–5 weeks)
**Goal:** prove the delay-tolerant design works even with no wireless link at all.

**Build:**
- **Sneakernet:** a signed `.omb` container for already-encrypted envelopes, with a small header and index. Import through the system file picker from local files, USB, or SD. Validate sizes and structure, dedupe, and enqueue.
- **Animated QR:** fountain-coded frames with transfer ID, length, hash, and frame index. Start at roughly 300–600 bytes per frame and a 4–16 KB transfer range. Show progress and allow resume.
- **NFC:** contact exchange below 1 KB, starting with NFC tags. Keep static QR as the universal fallback.

**Test scenarios:**
- Phone A exports a bundle → copy to USB stick → import on Phone C (never in contact) → message delivered to the recipient.
- Send a 2 KB message by animated QR with the camera deliberately missing frames.
- Verify two contacts' fingerprints by NFC tap.

**Done when:** a message travels A → USB stick → C → B with no radio link used.

---

#### Phase 3 — WiFi, Larger Payloads, iOS Kickoff (≈ 4–6 weeks)
**Goal:** fast local links, images/files, and cross-platform groundwork.

**Build:**
- **WiFi transport:** discover over BLE and upgrade to Wi-Fi Aware or Wi-Fi Direct for bulk data. Start with Android-to-Android.
- Use resumable chunks, manifests with hashes and chunk sizes/counts, and chunk bitmaps. Limit large transfers to Wi-Fi or opted-in internet and downscale images.
- Router upgrade: choose transports by cost/speed, multi-path for urgent messages.
- Smarter DTN routing (spray-and-wait style).
- Begin iOS app development and verify against shared golden vectors. Evaluate KMP reuse or a Swift implementation at that phase. Add Noise for live direct links.
- Freeze protocol v1 at the end of Phase 3. Fuzz header parsing and reassembly and add a security disclosure policy.

**Done when:** an image transfers over WiFi between two phones, and Android ↔ iOS can exchange a text message over Bluetooth.

---

#### Phase 4 — Ultrasonic Audio Hop (Experimental) (≈ 2–4 weeks)
**Goal:** short messages between nearby phones using only speaker and mic.

**Build:**
- Audio transport adapter built on a data-over-sound library.
- Tiny-payload mode for key fingerprints and short pings.
- Reliability tuning: retries, volume checks, noise tolerance, per-device calibration.

**Reality check:** device speakers/mics vary a lot. Success rate matters more than speed; clearly label it "experimental" in the UI.

**Done when:** two different phone models reliably exchange a ~50-byte message at close range in a quiet room.

---

### PART B — Hardware / Partner-dependent (later)

#### Phase 5 — LoRa / Meshtastic Bridge (≈ 4–8 weeks, plus hardware)
**Goal:** kilometer-range off-grid links.

**Hardware needed:** 2–3 LoRa boards (ESP32-based, Meshtastic-compatible), antennas, a way to power them.

**Build:**
- Phone ↔ LoRa node link over Bluetooth (or USB-OTG).
- Bridge via the Meshtastic phone API and carry end-to-end encrypted frames in its private-app channel.
- Tune fragmentation for roughly 200-byte packets and define a compact header profile for LoRa and audio.
- UI for node pairing, signal quality, and airtime/duty-cycle warnings.
- Region/frequency configuration to match local regulations.

**Test scenarios:**
- Message over LoRa between two phones with boards, kilometers apart, no internet.
- Mixed path: Phone A → BLE → LoRa → BLE → Phone B.

**Done when:** a 1 km+ field test delivers a message end-to-end with encryption intact.

---

#### Phase 6 — FM/AM/Shortwave via Acoustic Coupling (≈ 4–8 weeks, plus hardware)
**Goal:** extremely long-range, very low-bandwidth delivery.

**Hardware needed:** a radio receiver (and, for transmit, a licensed transmitter plus audio interface/cable), possibly a handheld or HF rig.

**Build:**
- Audio modem (tone-based modulation, error correction) for the phone.
- **Receive-only first:** decode data tones from a radio's speaker via the phone mic (or audio cable).
- Optional **transmit** after licensing: phone audio → radio mic/audio-in.
- For authorized amateur radio use, keep receive-only as the default, require a callsign for transmitting, and allow public plaintext with Ed25519 signatures. The adapter rejects encrypted payloads in this mode. Display a separate amber “PUBLIC, not encrypted” banner.
- Tiny-message formats and heavy forward error correction.

**Done when:** a short signed message is received from a radio broadcast/transmission and shows up as a verified message in the app.

---

#### Phase 7 — Satellite Direct-to-Cell / NTN Path (≈ 2–4 weeks + research)
**Goal:** make sure the app benefits from satellite connectivity where it exists.

**Plan:**
- Treat satellite as a **path for the existing Internet transport**: if the phone/plan provides data over satellite, the Nostr/relay transport should work with proper timeouts, retries and tiny-message mode.
- Add a slow-link profile with tiny messages, longer timeouts, and bridging and large file transfers disabled. Use an OS signal if available and provide a manual profile control.
- Build a dedicated adapter only if a public, documented API becomes available.

**Done when:** the app behaves gracefully (no timeouts spiral, tiny payloads) on a satellite-backed or throttled connection.

---

### Phase 8 — Hardening, Polish and Release (ongoing)
- Ship contact key rotation using key IDs and an old-key-signed transition. Verified contacts may accept a new key automatically after validating the old key's signature. Ratchet-style forward secrecy remains later work.
- Obtain independent security review of protocol and crypto before release. Until reviewed, label the app experimental and unaudited.
- Battery optimization (duty-cycled scanning, adaptive modes).
- Accessibility, localization, onboarding that explains each transport simply.
- Field tests in real crowds, buildings, outdoors.
- Docs, contribution guide, public protocol spec.
- Release in stages from CI debug builds to signed GitHub APKs with checksums, F-Droid, and Google Play internal/closed testing and staged rollout. Use TestFlight for later iOS testing. Version the protocol separately from the app.

---

## 11. Testing Strategy

| Level | What to test | How |
|-------|--------------|-----|
| **Unit** | Envelope, crypto, fragmentation, dedupe | Standard tests + property-based tests (random drops, reorderings, duplicates) |
| **Simulation** | Routing across many nodes and flaky links | `simulator/` with virtual transports and configurable loss/latency |
| **Integration** | Real phones over each transport | Scripted two/three-device test plans |
| **Field** | Range, crowds, interference, battery | Real-world walks, buildings, outdoor tests |
| **Security** | Replay, tampering, spoofing, spam | Adversarial tests; later, external audit |

---

## 12. Risks and Mitigations

| Risk | Impact | Mitigation |
|------|--------|------------|
| Trying to build all 10 transports at once | Project never ships | Strict phase gates; MVP is Phase 1 only |
| iOS background limits | Relaying unreliable on iPhones | Android-first; document iOS limitations honestly |
| Battery drain | Users uninstall | Duty-cycled scanning, adaptive modes, relay opt-out |
| Ultrasonic/optical unreliability | Bad UX | Label experimental; fall back to other transports |
| Security flaws in custom protocol | Real harm to users | Use vetted crypto; external review; careful marketing |
| Spam/abuse on open mesh | Network unusable | Rate limits, size limits, blocking |
| Legal/regulatory issues (radio) | Fines or confiscation | Start receive-only; follow local rules; require licence for transmit modes |
| Satellite access unavailable to third parties | Phase 7 limited | Treat as internet path; revisit as APIs open up |
| Hardware cost/availability | Delays | Buy a minimal kit only when Phase 5 starts |

---

## 13. Demo Scenarios (great for portfolio videos)

1. **Airplane-mode relay:** three phones in a line, message hops across Bluetooth.
2. **USB-stick delivery:** message crosses a room with no radio at all.
3. **Screen-to-camera:** a paragraph delivered via animated QR with deliberate missed frames.
4. **Mixed path:** internet → Bluetooth → LoRa → Bluetooth → phone (Part B).
5. **Blackout simulation:** switch off WiFi and mobile data, watch the app fail over automatically and show which transport is carrying each message.

---

## 14. Success Metrics

- Message delivery rate across a flaky multi-hop test network (target set per phase).
- Average delivery delay per transport.
- Battery drain per hour with the mesh running.
- Number of transports working reliably (not just "implemented").
- Zero known critical vulnerabilities at release.

---

## 15. Future Ideas

- Group chats and channels with passwords.
- Location-based channels (geohash style, as in Bitchat).
- Voice notes over fast links.
- Wearable/desktop clients.
- Emergency broadcast mode (one-to-many alerts).
- Mesh health map showing which transports connect which nodes.
- Pluggable community transports (e.g., Wi-Fi HaLow, other LPWAN radios).

---

## 16. Glossary

| Term | Meaning |
|------|---------|
| **BLE** | Bluetooth Low Energy |
| **DTN** | Delay-Tolerant Networking — store messages and forward them when a link appears |
| **Sneakernet** | Moving data by physically carrying storage media |
| **LoRa** | Long-range, low-power radio technology |
| **Meshtastic** | Open-source LoRa mesh messaging project |
| **Nostr** | Simple decentralized protocol using relays to pass signed messages |
| **NTN** | Non-Terrestrial Network (satellite-based mobile connectivity) |
| **Noise Protocol** | Framework for building modern encrypted handshakes |
| **HPKE** | Hybrid Public Key Encryption, a standard for encrypting to a public key without a live handshake |
| **Fountain code** | Rateless error-correcting code; receiver can rebuild data from any sufficient set of pieces |
| **TTL** | Time/hops to live — limit on how far a message may be relayed |

---

## 17. References and Starting Points

- Bitchat repository and technical whitepaper (study the dual Bluetooth + Nostr design)
- Meshtastic documentation and protobuf definitions
- `ggwave` (data-over-sound library)
- Noise Protocol Framework specification
- DTN Bundle Protocol v7 (RFC 9171) for delay-tolerant design ideas
- libsodium documentation
- Android developer docs: Bluetooth LE, Wi-Fi Aware / Wi-Fi Direct, NFC, USB host, CameraX

---

## 18. First Steps (this week)

1. Start [Phase 0 in the two-person build plan](build-plan.md). Person A drafts the protocol and storage contracts while Person B runs the physical BLE spike and prepares the Android-facing contracts.
2. Write and review `protocol-spec.md` and `threat-model.md` together. Freeze the five contracts and get the empty build through CI.
3. Build the core, simulator, and in-memory stores in parallel with BLE against a frame harness and the UI against a fake service.
4. Add durable storage, key wrapping, and Nostr while wiring the Android app to the real core, service, and red theme.
5. Run the three-phone airplane-mode relay and the complete Phase 1 acceptance checks together.

> Remember: a reliable Phase 1 (internet + Bluetooth + store-and-forward) is already a strong, shippable project. Every later transport is a bonus built on the same core.
