# OmniMesh Threat Model (Phase 0 Draft — v0.1)

> **Status:** Person A initial draft for **AB0.1** (joint task). Sections marked **[PENDING PERSON B REVIEW / INPUT]** require Person B's **B0.1** BLE spike findings, **B0.2** Android service/UI review, and joint sign-off before **AB0.2** contract freeze.
> **Scope:** Phase 1 MVP (Core engine, BLE mesh, opt-in Nostr internet transport, Room/SQLCipher + Android Keystore persistence, Panic Wipe).
> **Authority:** Aligns with [OmniMesh-Project-Doc.md](OmniMesh-Project-Doc.md) §7, [protocol-spec.md](protocol-spec.md), [transport-contract.md](transport-contract.md), and [storage-and-keystore-contract.md](storage-and-keystore-contract.md).

---

## 1. Security Goals and Explicit Non-Goals (v1)

### Protected Against (v1)
- **Casual eavesdroppers** on BLE radio, Wi-Fi/ISP paths, and public Nostr relays reading message content or sender identity.
- **In-transit tampering** by malicious relays or active MitM attackers (AEAD + AAD + inner Ed25519 signatures).
- **Sender spoofing** after out-of-band fingerprint verification (and clear key-change alerts if a contact's key changes).
- **Relay nodes reading encrypted content** or linking sender to message on the wire.
- **Unauthorized background internet leaks** when Internet Mode is `OFF` (hard router + adapter cutoff).
- **Offline forensic extraction of stored data after Panic Wipe** (hardware Keystore master wrapping key deleted first).

### Explicitly Out of Scope / Not Protected Against (v1)
- **Global passive adversary performing traffic analysis** (timing, IP correlation on Nostr, physical proximity tracking).
- **Compromised or rooted Android device** (malware with root/runtime memory access).
- **Physical seizure of an unlocked phone** before Panic Wipe is triggered (device screen lock and full-disk encryption remain the user's responsibility).
- **Relay nodes observing *that* an opaque packet passed through** (and approximate size bucket / coarse 1-hour expiry window).
- **Post-compromise forward secrecy / ratcheting** (long-term static X25519 decryption key in Phase 1; Noise live sessions arrive in Phase 3, key rotation in Phase 8, ratcheting later).
- **Marketing disclaimer:** Until an independent third-party cryptographic and protocol audit is completed (Phase 8), OmniMesh MUST be labeled **experimental and unaudited** and MUST NOT be marketed as safe for high-risk activists or hostile state adversaries.

---

## 2. System Trust Boundaries

```text
+-------------------------------------------------------------------+
| TRUSTED ZONE: Local Unlocked Device Process                       |
|  - Android Keystore (Hardware TEE / StrongBox) -> AES-256-GCM     |
|  - Core Engine (Crypto, Envelope, Router, Policy)                 |
|  - Encrypted SQLCipher DB (Messages, Queue, Contacts, Settings)   |
|  - Jetpack Compose UI & Foreground Service  [B to review]         |
+========================+========================+=================+
                         |                        |
        [Boundary A: Local Radio]       [Boundary B: Optional Internet]
                         |                        |
                         v                        v
+---------------------------------+  +------------------------------+
| UNTRUSTED: BLE Mesh Neighbors   |  | UNTRUSTED: Public Nostr      |
|  - Malicious / spoofed relays   |  |  Relays & ISP / Network      |
|  - Packet sniffers & jammers    |  |  - See IP, timing, relay URL |
|  - Flood / malformed injectors  |  |  - Can drop, replay, flood   |
+---------------------------------+  +------------------------------+
```

---

## 3. Threat Analysis and Mitigations (Person A Contribution)

### 3.1 Cryptography, Wire Format, and Sender Confidentiality
| ID | Threat | Attack Vector | Mitigation in Phase 0 Spec | Residual Risk / Status |
| --- | --- | --- | --- | --- |
| `T-01` | Relay reads content or identifies sender | Relay inspects wire header or payload | Sender `ed25519_pk`, `x25519_pk`, `key_id`, `signature`, timestamps, and text are all inside XChaCha20-Poly1305 ciphertext; `recipient_tag` is per-message blinded via `HMAC-SHA256(rcpt_pk, msg_id || eph_pk)`. | Size bucket (`320..4096` B) and 1-hour quantized `relay_expiry_sec` remain visible to relays. |
| `T-02` | Header field tampering (e.g., swapping `DIRECT_MESSAGE` to `DELIVERY_RECEIPT`, altering `msg_id` or `relay_expiry_sec`) | Malicious relay modifies immutable header bytes before forwarding | All immutable header fields (`version`, `msg_type`, `immutable_flags`, `msg_id`, `relay_expiry_sec`, `total_encrypted_len`) plus `recipient_tag` and `eph_pk` are authenticated in the 81-byte AEAD AAD. | `ttl` is mutable by design; relays cap outgoing `ttl <= 6` and drop `ttl > 15`. |
| `T-03` | Nonce reuse or weak key derivation | Reusing symmetric keys/nonces across messages | Fresh CSPRNG ephemeral X25519 keypair + random 128-bit `msg_id` per message; RFC 5869 HKDF-SHA256 binds `(eph_pk, rcpt_pk, msg_id)` into unique single-use 32B AEAD key and 24B nonce; low-order/zero X25519 outputs rejected. | Depends on OS CSPRNG (`randombytes_buf`). |
| `T-04` | Compression side-channel / LZ4 decompression bomb (CVE-2025-12183) | Attacker crafts tiny ciphertext that decompresses to gigabytes or triggers native OOB read | Use maintained `at.yawk.lz4:lz4-java` with `LZ4Factory.safeInstance().safeDecompressor()` ONLY; enforce `uncompressed_len <= 4,091` B and `ratio <= 16x`; pad AFTER compression to fixed size buckets. | CRIME-style chosen-plaintext compression oracle does not apply to static store-and-forward messages without attacker-controlled secret concatenation. |
| `T-05` | Replay attack after `SeenCache` expiry | Attacker captures a frame and replays it >24 hours later | Dual-bound expiry: relays drop `relay_expiry_sec + 5 min < now`; recipients strictly verify Ed25519-signed `inner.expires_at_ms + 5 min >= now` and retain `DeliveredMarker` through expiry + grace. | Replays within 24h while `SeenCache` is pruned under extreme flood (>10,000 frames) are still blocked at recipient by `DeliveredMarker`. |
| `T-06` | Compromised long-term X25519 key decrypts past traffic | Device seized/compromised later; attacker recorded past BLE/Nostr frames | **Known v1 limitation:** Offline store-and-forward uses static recipient X25519 public key (no live handshake). Mitigated partially by Panic Wipe, Phase 3 Noise sessions for live links, and Phase 8 key rotation. | Documented transparently in v1 threat model. |

### 3.2 Opaque Relay Abuse, Fragmentation, and DoS
| ID | Threat | Attack Vector | Mitigation in Phase 0 Spec | Residual Risk / Status |
| --- | --- | --- | --- | --- |
| `T-07` | Poisoned fragment DoS | Malicious relay injects bogus fragment `k` with an honest `msg_id` before the legitimate fragment arrives | On duplicate `(msg_id, frag_index)` with different digest: drop newcomer & flag `CONFLICTING_FRAGMENT`. On completed reassembly whose AEAD fails: evict partial assembly and **do NOT set `DeliveredMarker`** so honest retransmission can recover. | Active local attacker racing every fragment can delay delivery; bounded by neighbor rate limits. |
| `T-08` | Unbounded relay storage / memory exhaustion | Attacker floods inflated `relay_expiry_sec` (e.g. year 2099) or thousands of partial fragments | Relays ignore untrusted header extensions beyond `min(relay_expiry_sec, now + 24h)`; hard caps: `8` incomplete assemblies/neighbor, `64` global, `10 min` timeout, `10,000` `SeenCache` entries, `512` relay queue frames, `10` msg/min/neighbor (burst `20`), `5` frags/sec/neighbor (`20` global). | Extreme local RF jamming or Sybil BLE MAC rotation can still degrade local throughput (**B to review** in BLE spike). |
| `T-09` | Receipt oracle / spam amplification | Unknown or blocked attacker sends messages to probe whether a target device is online via auto-receipts | Unknown senders are placed in Message Requests (`UNKNOWN_REQUEST`) and **never** receive automatic delivery receipts. Blocked senders are silently dropped with zero receipts. | Known contacts still receive receipts when online (expected UX). |

### 3.3 Contact Identity and Trust Changes
| ID | Threat | Attack Vector | Mitigation in Phase 0 Spec | Residual Risk / Status |
| --- | --- | --- | --- | --- |
| `T-10` | Man-in-the-middle key substitution during contact exchange | Attacker swaps QR/copy-paste key in transit | Contacts default to `UNVERIFIED`; out-of-band 120-bit fingerprint comparison promotes to `VERIFIED`; any subsequent key mismatch transitions contact to `KEY_CHANGED` (clearing `VERIFIED`) with prominent warning. | Users who skip fingerprint verification remain vulnerable to initial MITM on untrusted copy/paste channels. |

### 3.4 Storage, Key Wrapping, and Panic Wipe
| ID | Threat | Attack Vector | Mitigation in Phase 0 Spec | Residual Risk / Status |
| --- | --- | --- | --- | --- |
| `T-11` | Plaintext data left in Android backups or unencrypted SQLite | Cloud backup extraction, ADB backup, or offline flash read | `android:allowBackup="false"`, `dataExtractionRules` excluding all domains, `noBackupFilesDir/keys/`, full SQLCipher encryption with random 32-byte key wrapped by hardware-backed Android Keystore AES-256-GCM. | Unlocked device with active runtime access is out of v1 scope. |
| `T-12` | Interrupted Panic Wipe leaves recoverable data | Device powered off mid-wipe before files finish deleting | **Key-first wipe:** Android Keystore alias `omnimesh.master.wrap.v1` is deleted FIRST (making `db_key.wrap`, `identity_keys.wrap`, and `omnimesh.db` immediately cryptographically unrecoverable), followed by file deletion and crash-recovery sentinel cleanup on next boot. | Flash wear-leveling may retain ciphertext blocks, which are unreadable without the destroyed hardware key. |
| `T-13` | Queue loss on crash or internet toggle-off | App killed mid-send or user turns off Internet Mode | Save-before-send ACID transaction persists outbound message + fragments before any `Transport.send()`; disabling Internet Mode preserves queued entries for local BLE delivery. | Hardware storage failure remains unrecoverable. |

### 3.5 Opt-In Internet Mode (Nostr) and Metadata Exposure
| ID | Threat | Attack Vector | Mitigation in Phase 0 Spec | Residual Risk / Status |
| --- | --- | --- | --- | --- |
| `T-14` | Silent background internet leak | App contacts Nostr relays before user opt-in or after disabling Internet Mode | Default `InternetMode.OFF`; router blocks `TransportCategory.INTERNET`; `NostrTransport.stop()` terminates all WebSockets and subscriptions within `<= 250 ms`; conformance test `TC-11` asserts `0` sockets/requests in `OFF`. | OS/third-party apps outside OmniMesh are outside app control. |
| `T-15` | Nostr relay correlates sender/recipient identities | Relay inspects event `pubkey` or static `#p`/`#t` tags | Every Nostr event is signed by a fresh **throwaway** secp256k1 keypair (`pubkey` unlinkable to OmniMesh identity); `created_at` jittered up to 5 min; Own-Message discovery uses a **daily-rotating HMAC `#t` mailbox tag** (`om1-m-...`). | Relay still sees client IP address, connection timing, and same-day correlation of mailbox tag fetches (explicitly disclosed on first-use screen; Tor/proxy is optional later hardening). |
| `T-16` | Bridge abuse / battery & data exhaustion | Malicious mesh peers flood a bridge phone with internet traffic | Bridge mode requires explicit separate opt-in; capped at `10` bridged frames/min (burst `20`), `480` B/frame, `512 KB/hr`, and auto-pauses below `20%` battery when unplugged. | Bridge operator still exposes their own IP address to Nostr relays (disclosed before opt-in). |

---

## 4. Sections Pending Person B Input (**AB0.1** Handoff)

> **[PENDING PERSON B REVIEW / INPUT — B0.1 & B0.2]**
> Person B should add findings and review comments in the sections below after completing **B0.1** (BLE feasibility spike) and **B0.2** (`MessagingService` & Android skeleton):

### 4.1 BLE Physical-Layer & Ephemeral Advertising Threats *(Pending B0.1)*
- [ ] Record observed Android BLE MAC/RPA rotation behavior and ephemeral advertising token rotation interval on the 3 physical test devices.
- [ ] Assess GATT unauthenticated read/write spoofing, MTU negotiation downgrade attacks, and connection-slot exhaustion on tested OEM devices.
- [ ] Record OEM background/Doze kills and foreground-service restart risks affecting reliable relay and panic-wipe teardown.

### 4.2 Android UI, Consent, and Permission Threats *(Pending B0.2)*
- [ ] Review Internet Mode red-theme visibility (light/dark WCAG contrast, non-color text/icon cues, persistent notification one-tap "Turn off").
- [ ] Review panic-wipe gesture usability vs. accidental trigger risk (triple-tap + cancellable 3-second countdown) and behavior if app is backgrounded mid-countdown.
- [ ] Review permission-revocation handling (Android 12+ BLE permissions, notifications) so failures degrade safely without leaking traffic to internet.

---

## 5. Joint AB0.1 Review & Approval Checklist

| Review Item | Person A Status | Person B Status |
| --- | --- | --- |
| Trust boundaries & v1 non-goals | Drafted (A0.1/A0.2) | Pending review |
| Wire format, crypto composition & sender-in-ciphertext | Drafted ([protocol-spec.md](protocol-spec.md)) | Pending review |
| Opaque relay retention & abuse/DoS bounds | Drafted ([protocol-spec.md](protocol-spec.md) §§7, 9) | Pending review + B0.1 BLE MTU check |
| Nostr mailbox discovery & bridge privacy trade-off | Drafted ([protocol-spec.md](protocol-spec.md) §8.2) | Pending review |
| Storage durability, SQLCipher/Keystore & key-first wipe | Drafted ([storage-and-keystore-contract.md](storage-and-keystore-contract.md)) | Pending review |
| BLE spike findings, foreground service & UI consent threats | Awaiting B0.1 / B0.2 | Pending B0.1 / B0.2 |
| Both contributors confirm build & CI run | Awaiting B0.2 skeleton | Pending B0.2 |
