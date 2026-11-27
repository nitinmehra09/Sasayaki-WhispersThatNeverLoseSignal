# OmniMesh Later-Phases Protocol Extensions (Phases 2–8)

> **Owner:** Person A (Core and data)  
> **Status:** Implemented & verified in `:core`, `:transports:internet-nostr`, `:app-android` (`com.omnimesh.app.data`), and `:simulator` on branch `person-a/independent-phases-1-to-8`. Wire values remain subject to the Phase 0 `AB0.2` freeze and Phase 3 v1 protocol freeze (`docs/core-sharing-and-v1-freeze.md`).  
> **References:** [OmniMesh-Project-Doc.md](OmniMesh-Project-Doc.md) §10, [protocol-spec.md](protocol-spec.md), [threat-model.md](threat-model.md).

---

## 1. Phase 2 — Zero-Radio Transports

### 1.1 NFC Contact Exchange (`< 1 KB` NDEF Payload)
- **Implementation:** `com.omnimesh.core.nfc.NfcContactPayloadCodec` (`:core`, zero `android.nfc.*` imports).
- **Policy:** Contact-only (public Ed25519 key, public X25519 key, derived 8-byte `key_id`, display name). **Never** carries private keys or chat messages.
- **Wire format:** Single-record NFC Forum NDEF Well-Known Type URI (`TNF = 0x01`, `Type = "U"`, URI identifier code `0x00`) wrapping the canonical `omnimesh://c/v1/<base64url>` payload shared with static QR / copy-paste fallback (`ContactCardUriCodec`).
  - Short record (`payloadLen <= 255`): `[0xD1, 0x01, len(1B), 'U', 0x00, uri_utf8...]`
  - Long record (`256..1024`): `[0xC1, 0x01, len(4B BE), 'U', 0x00, uri_utf8...]`
- **Bounds:** `MAX_NFC_PAYLOAD_BYTES = 1024` bytes (`< 1 KB`, typical contact card `~160–220` B fitting NTAG213/215/216).
- **Validation:** Verifies `card_version == 1`, display name `1..64` UTF-8 bytes, 32-byte keys, non-zero X25519 key, and `key_id == SHA-256("omnimesh.v1.keyid" || ed25519_pk || x25519_pk)[0..8]`.

### 1.2 Signed `.omb` Sneakernet Bundle Container
- **Implementation:** `com.omnimesh.core.bundle.OmbBundleCodec`.
- **Use case:** Offline transfer of already-encrypted OmniMesh v1 wire frames via USB OTG drives, SD cards, or system file picker with zero radio transmissions.
- **Binary layout (Big-Endian):**
  1. `magic` (4 B): ASCII `"OMB1"`
  2. `version` (1 B): `0x01`
  3. `created_at_ms` (8 B), `expires_at_ms` (8 B)
  4. `exporter_ed25519_pk` (32 B)
  5. `entry_count` (4 B, `1..1000`)
  6. Repeated `entry_count` times: `frame_len` (2 B uint16, `32..480`) + raw encrypted wire frame
  7. Trailing `signature` (64 B): Ed25519 detached signature over `"omnimesh.v1.omb.bundle" || SHA-256(unsigned_bytes)`
- **Bounds & Security:**
  - `MAX_BUNDLE_BYTES = 2 MB`, `MAX_ENTRIES = 1,000`, hard retention cap `MAX_RETENTION_MS = 7 days` (`604,800,000 ms`).
  - Import validates magic, version, retention window, expiry (`+5 min` clock-skew grace), Ed25519 signature, and every embedded wire frame header via `WireFrameCodec.parseAndValidate`, deduplicating identical frames by content digest.
  - Carriers cannot decrypt embedded frames; they decrement TTL (`WireFrameCodec.decrementTtlForRelay`) and re-sign a new `.omb` bundle for the next hop.

### 1.3 Animated QR Rateless LT Fountain Stream
- **Implementation:** `com.omnimesh.core.fountain.LtFountainEncoder` / `LtFountainDecoder` / `FountainFrame`.
- **Use case:** Air-gapped optical transfer of `4–16 KB` payloads (bounded to `MAX_TRANSFER_BYTES = 32 KB`) across unreliable phone cameras without needing per-frame ACKs.
- **Frame layout (Big-Endian):** `transfer_id(16B) || total_bytes(4B) || sha256(32B) || block_size(2B, 64..600) || block_count(2B) || frame_index(4B) || degree(2B) || block_indices(degree * 2B) || xor_payload(block_size B)`.
- **Decoding & Hardening:** Emits systematic single-block drops (`0..K-1`) first, then Soliton-inspired XOR repair droplets indefinitely. Belief-propagation peeling tracks exact progress (`0.0..1.0`) and verifies full SHA-256 on completion. `FountainFrame.decodeBytes` strictly enforces `totalBytes <= 32 KB`, `blockSize in 64..600`, exact `blockCount`, `frameIndex >= 0`, and in-range `blockIndices` to prevent untrusted-QR OOM/DoS.

---

## 2. Phase 3 — High-Speed Local Upgrades, Smart DTN & Live Sessions

### 2.1 Resumable Large Transfers (Fast-Path Only)
- **Implementation:** `com.omnimesh.core.chunking.LargeTransferPolicy`, `ResumableChunkSplitter`, `ResumableChunkReceiver`.
- **Eligibility gate:** Permitted **only** on `TransportKind.WIFI` or opted-in `TransportKind.INTERNET_NOSTR` when `isSatelliteSlowLink == false`. Strictly rejected on BLE, LoRa, Audio, Sneakernet, and Satellite slow-link.
- **Resumability:** Splits payloads into `16 KB` chunks with per-chunk SHA-256 and whole-file SHA-256 in `ChunkManifest`. Receiver exposes `receiptBitmap()` / `missingChunkIndices()` and rejects any corrupt chunk before assembly.

### 2.2 Cost-Based Multi-Path Selection & Binary Spray-and-Wait
- **Implementation:** `com.omnimesh.core.routing.CostBasedTransportSelector`, `SprayAndWaitBudget`.
- **Cost model:** Scores available transports by privacy (`LOCAL_PROXIMITY = 0`, `INTERNET_METADATA = +50`), battery (`LOW = 0`, `MEDIUM = +15`, `HIGH = +35`), latency (`FAST = 0`, `MEDIUM = +10`, `SLOW = +25`, `DELAYED = +40`), and metered flag (`+20`).
- **Policy:** Normal messages choose the cheapest eligible transport; urgent messages fan out across all eligible transports while still enforcing `InternetMode` (`OFF` blocks all internet; `OWN_MESSAGES` blocks third-party relayed internet; `BRIDGE` permits bounded relay).
- **Spray-and-Wait:** Binary copy splitting (`handoff = floor(L / 2)`, `retain = ceil(L / 2)` until `L == 1` Wait phase) bounds mesh flood amplification.

### 2.3 Live Direct-Link Encryption (`Noise_XX_25519_ChaChaPoly_SHA256`)
- **Implementation:** `com.omnimesh.core.noise.NoiseXxHandshake`, `NoiseCipherState`, `NoiseTransportSession`.
- **Use case:** Mutual-authentication, forward-secret session encryption over live direct Wi-Fi Direct / LAN links (while keeping the Phase 1 sealed store-and-forward envelope for offline/multi-hop DTN delivery).
- **Primitives:** Exclusively vetted `CryptoBackend` libsodium calls (X25519, SHA-256, HMAC-SHA256 HKDF, IETF ChaCha20-Poly1305 with 12-byte little-endian counter nonce). Ephemeral private keys, chaining key, and handshake key are zeroized in `split()`; transport keys are zeroized in `destroy()`.

---

## 3. Phase 4 & Phase 5 — Compact Audio & LoRa / Meshtastic Narrow-Link

### 3.1 Experimental Ultrasonic / Audio Tiny Frames (`<= 57 B`)
- **Implementation:** `com.omnimesh.core.compact.TinyAudioFrameCodec`.
- **Layout:** `[magic=0xA4(1B), type(1B: PING=0x01 / FINGERPRINT=0x02 / SHORT_TEXT=0x03), short_msg_id(4B), len(1B, 1..48), payload(len B), crc16_ccitt(2B BE)]`.
- **Scope:** Designed for tiny close-range key-fingerprint exchange and short pings over experimental acoustic modems; never carries large encrypted attachments.

### 3.2 LoRa / Meshtastic Narrow-Link Profile (`<= 200 B`, `maxHops = 3`)
- **Implementation:** `com.omnimesh.core.compact.LoraNarrowLinkProfile`, `LoraRegionProfile`.
- **Fragmentation:** Reuses the exact Phase 1 32-byte wire header with `LORA_FRAG_PAYLOAD_BYTES = 168 B` so every wire frame fits in `<= 200 B` (`LORA_MAX_FRAME_BYTES`).
- **Flood & Regulatory Controls:**
  - `LORA_MAX_HOPS = 3` (relayed TTL clamped via `clampTtlForLoraRelay` to `<= 2`).
  - Regional airtime duty-cycle enforcement (`IN_865`: 1.0%, `EU_868`: 1.0%, `US_915`: 10.0%) via `allowsAirtime(region, usedMs, nextMs)`.

---

## 4. Phase 6 — Amateur Radio Receive-First Signed-Only Public Mode

- **Implementation:** `com.omnimesh.core.publicmode.AmateurRadioPublicCodec`.
- **Regulatory Invariant:** Encrypting payloads on amateur radio bands is generally prohibited by law. Public mode operates on a **strictly separated** message type (`msg_type = 0x80`, `PUBLIC_SIGNED`) carrying plaintext UTF-8 (`1..200 B`) authenticated with Ed25519.
- **Layout:** `[version=0x01(1B), msg_type=0x80(1B), msg_id(16B), created_at_ms(8B), sender_ed25519_pk(32B), callsign_len(1B), callsign_ascii, text_len(2B), text_utf8, ed25519_sig(64B)]`, signed over `"omnimesh.v1.public.radio" || unsigned_bytes`.
- **Transmit & Receive Gate:**
  - Transmit requires a valid licensed callsign matching `^[A-Z0-9]{3,10}(-[0-9]{1,2})?$`.
  - `rejectEncryptedFrame(...)` runs on **both** TX and RX and throws `EncryptedPayloadForbiddenInPublicModeException` for any encrypted Phase 1 frame (`msg_type = 0x01 / 0x02`) or any non-`0x80` type.

---

## 5. Phase 7 — Satellite Slow-Link Nostr Profile

- **Implementation:** `com.omnimesh.transport.nostr.NostrLinkProfile.SATELLITE_SLOW_LINK` in `:transports:internet-nostr`.
- **Behavior:** Reuses the existing `NostrTransport` adapter (never adding unauthorized background connections) with constrained parameters:
  - `maxFrameBytes = 256` (small emergency text only; blocks large transfers via `LargeTransferPolicy`).
  - `allowBridging = false` (never relays third-party traffic over expensive satellite links).
  - Elevated connect/read/write timeouts (`30 s`) and `45 s` ping interval for high-latency GEO/LEO links.
  - Strictly obeys `InternetMode.OFF` zero-I/O and immediate socket shutdown invariants.

---

## 6. Phase 8 — Contact Key Rotation & Grace-Period Decryption

- **Implementation:** `com.omnimesh.core.rotation.KeyRotationManager` (`:core`), `InMemoryKeyStore.rotateIdentity()`, and `AndroidKeyStoreManager.rotateIdentityAndSignStatement(...)` (`:app-android`).
- **Dual-Signed Transition (`KeyRotationStatement`):**
  - Canonical body: `version(1B) || old_ed25519_pk(32B) || old_key_id(8B) || new_ed25519_pk(32B) || new_x25519_pk(32B) || new_key_id(8B) || issued_at_ms(8B) || expires_at_ms(8B)`.
  - `old_key_signature`: Ed25519 over `"omnimesh.v1.keyrot.old" || body` (proves continuity from retiring identity).
  - `new_key_signature`: Ed25519 over `"omnimesh.v1.keyrot.new" || body` (proves possession of new identity).
- **Contact Trust Rules:**
  - `VERIFIED` contact with valid dual signature & matching `old_key_id` -> auto-accepts and **preserves `VERIFIED`** (`previousKeyId` recorded).
  - `UNVERIFIED` contact with valid dual signature -> updates keys with `KEY_CHANGED` (explicit user confirmation required).
  - `BLOCKED` / unknown / expired / forged signature -> rejected without state change.
- **Local Grace-Period Decryption:** `AndroidKeyStoreManager` atomically persists up to `MAX_RETIRED_DECRYPTION_KEYS = 4` retired X25519 decryption keys inside `identity_keys.wrap` (encrypted under Android Keystore AES-256-GCM) while immediately zeroizing the retiring Ed25519 signing seed.
