# OmniMesh Protocol Specification (Phase 0 Draft — v0.1)

> **Status:** Draft by Person A (**A0.1**) — pending joint review (**AB0.1**) and dual approval (**AB0.2**).
> **Authority:** Implements the requirements in [OmniMesh-Project-Doc.md](OmniMesh-Project-Doc.md) and [build-plan.md](build-plan.md).
> **Related Artifacts:**
> - Protobuf schema: [omnimesh.proto](proto/omnimesh.proto)
> - Transport contract & conformance suite: [transport-contract.md](transport-contract.md)
> - Storage & KeyStore contract: [storage-and-keystore-contract.md](storage-and-keystore-contract.md)
> - Threat model draft: [threat-model.md](threat-model.md)
> - Golden test vectors & verifier: [phase0-golden-vectors.json](vectors/phase0-golden-vectors.json), [verify_vectors.py](vectors/verify_vectors.py)

---

## 1. Scope and Design Goals

This specification freezes the Phase 1 wire format, cryptographic composition, fragmentation and deduplication rules, opaque relay retention bounds, retry policy, signed delivery receipts, contact card encoding, and Nostr internet transport framing.

**Core invariants enforced by this specification:**
1. **End-to-end protection independent of transport:** Every Phase 1 message and receipt is signed with Ed25519 and encrypted with ephemeral X25519 + HKDF-SHA256 + XChaCha20-Poly1305 before fragmentation or transport selection.
2. **Sender identity inside ciphertext:** Relays and network observers never see sender public keys, recipient public keys, timestamps inside the message, or signatures in the wire header.
3. **Opaque, bounded relay behavior:** Relays parse only the fixed binary header, decrement `ttl`, dedupe on `(msg_id, frag_index)`, drop conflicting content, and bound storage retention without ever decrypting the body.
4. **Cross-transport fragment compatibility:** A message is fragmented once by the sender into canonical frames so fragments can travel over different transports (e.g., BLE and Nostr) and deduplicate cleanly without false conflicts.
5. **Deterministic interoperability:** All encodings use big-endian (network byte order) unsigned/signed integers unless explicitly marked otherwise, with canonical signed bytes and machine-verified golden vectors.

---

## 2. Protocol Constants and Phase 1 Bounds

| Parameter | Symbol | Phase 1 Value | Hard Wire Limit | Notes |
| --- | --- | --- | --- | --- |
| Protocol version | `PROTOCOL_VERSION` | `0x01` | `0x01..0xFF` | `0x00` invalid |
| v1 Header length | `V1_HEADER_LEN` | `32` bytes | `32..64` bytes (forward-compat) | Exact `32` for `v1` |
| Default hop limit | `DEFAULT_TTL` | `7` | `15` | Relays cap forwarded `ttl <= 6` |
| Default message expiry | `DEFAULT_EXPIRY_MS` | `86,400,000` ms (24 h) | — | Phase 2 sneakernet max: 7 days |
| Clock skew grace | `CLOCK_SKEW_GRACE_MS` | `300,000` ms (5 min) | — | Applies to creation & expiry checks |
| Relay expiry bucket | `RELAY_EXPIRY_QUANTUM_SEC` | `3,600` s (1 h) | — | Coarse header hint (rounded up) |
| Max UTF-8 chat text | `MAX_CHAT_TEXT_BYTES` | `3,584` bytes | — | Keeps full Protobuf <= `4,091` B |
| Max uncompressed inner bytes | `MAX_UNCOMPRESSED_BYTES` | `4,091` bytes | `4,091` bytes | `4,096 - 5` container header |
| Max LZ4 expansion ratio | `MAX_LZ4_RATIO` | `16`x | `16`x | Anti-decompression-bomb guard |
| Plaintext padding buckets | `PADDING_BUCKETS` | `{320, 512, 1024, 2048, 4096}` B | `4,096` B | Fixed discrete sizes |
| Encrypted blob overhead | `ENC_BLOB_OVERHEAD` | `56` bytes | `56` bytes | `8B tag + 32B eph_pk + 16B MAC` |
| Allowed encrypted blob lengths | `VALID_BLOB_LENS` | `{376, 568, 1080, 2104, 4152}` B | `4,608` B (forward-compat) | `bucket + 56` |
| Canonical fragment payload size | `CANONICAL_FRAG_PAYLOAD_BYTES` | `448` bytes *(AB0.1 BLE spike check)* | `<= 4,152` B | Max v1 frame = `32 + 448 = 480` B |
| Max fragments per message | `MAX_FRAG_TOTAL` | `32` | `255` | `ceil(4152 / 448) = 10` (or `21` at `200` B) |
| Incomplete assemblies / neighbor | `MAX_INCOMPLETE_PER_NEIGHBOR` | `8` | — | Global cap: `64` active assemblies |
| Reassembly timeout | `REASSEMBLY_TIMEOUT_MS` | `600,000` ms (10 min) | — | Monotonic/wall bounded |
| Seen cache max entries | `SEEN_CACHE_MAX_ENTRIES` | `10,000` | — | Bounded eviction by expiry/LRU |
| Per-neighbor rate limit | `NEIGHBOR_MSG_PER_MIN` | `10` msg/min, burst `20` | — | Token bucket per peer |
| Relay fragment rate limit | `RELAY_FRAGS_PER_SEC` | `20` frags/sec global, `5` /peer | — | Token bucket per transport |

> **AB0.1 Checkpoint (Person B BLE Spike Dependency):** `CANONICAL_FRAG_PAYLOAD_BYTES = 448` produces a `480`-byte max wire frame, fitting short messages and receipts in **1 single frame** and fitting within a single BLE 517-byte ATT MTU write (`512` B ATT payload). If **B0.1** shows that target Android test phones frequently fail to negotiate ATT MTU >= 512 and BLE link-layer chunking is undesirable, the team may adjust `CANONICAL_FRAG_PAYLOAD_BYTES` to `200` bytes (max frame `232` B, fitting 247-byte ATT MTU) before **AB0.2** freeze and regenerate the golden vectors.

---

## 3. Outer Wire Frame Format

Every transport adapter transmits and receives complete **Wire Frames**. All multi-byte integers are **big-endian**.

### 3.1 Fixed 32-Byte Binary Header (Protocol v1)

| Byte Offset | Length | Field | Type | Mutability | Description |
| ---: | ---: | --- | --- | --- | --- |
| `0` | 1 | `version` | `uint8` | Immutable | Protocol version. `0x01` for v1. `0x00` is invalid. |
| `1` | 1 | `header_len` | `uint8` | Immutable | Total header length in bytes. MUST be `32` for `version == 0x01`. |
| `2` | 1 | `msg_type` | `uint8` | Immutable | `0x01` = `DIRECT_MESSAGE`, `0x02` = `DELIVERY_RECEIPT`. `0x00` invalid; `0x80` reserved for Phase 6 `PUBLIC_SIGNED` (rejected in Phase 1). |
| `3` | 1 | `flags` | `uint8` | Split | Bits `0..6` immutable (`flags & 0x7F`); bit `7` (`0x80`) reserved mutable. See §3.2. |
| `4` | 1 | `ttl` | `uint8` | **Mutable** | Remaining hop count (`0..15`). Sender sets `7` by default. Relays decrement by `1`. |
| `5` | 1 | `frag_index` | `uint8` | Immutable | Zero-based fragment index (`0 <= frag_index < frag_total`). |
| `6` | 1 | `frag_total` | `uint8` | Immutable | Total fragment count (`1 <= frag_total <= 32` in v1). |
| `7` | 1 | `reserved` | `uint8` | Immutable | MUST be `0x00` in v1. |
| `8..23` | 16 | `msg_id` | `bytes[16]` | Immutable | Cryptographically random 128-bit message identifier. |
| `24..27` | 4 | `relay_expiry_sec` | `uint32` | Immutable | Coarse UTC expiry in Unix seconds, quantized UP to a 1-hour boundary (`ceil(expires_at_ms / 3_600_000) * 3600`). |
| `28..29` | 2 | `payload_len` | `uint16` | Immutable | Byte length of the fragment payload immediately following the header (`>= 1`). |
| `30..31` | 2 | `total_encrypted_len` | `uint16` | Immutable | Total byte length of the complete reassembled Encrypted Payload Blob across all fragments. |
| `32..header_len-1` | `header_len - 32` | `header_ext` | `bytes` | Immutable | Empty (`0` bytes) for `version == 0x01`. Preserved verbatim by forward-compatible relays for newer versions. |
| `header_len..end` | `payload_len` | `frag_payload` | `bytes` | Immutable | Slice of the Encrypted Payload Blob for `frag_index`. |

**Exact frame length invariant:** `frame.size == header_len + payload_len`. Any trailing or missing bytes MUST cause immediate rejection (`MALFORMED_FRAME`).

### 3.2 Flags Bitfield

| Bit | Mask | Mutability | Meaning |
| --- | --- | --- | --- |
| `0` | `0x01` | Immutable | `FLAG_FORWARD_COMPAT`: Set (`1`) if a newer protocol version keeps offsets `0..31` compatible with v1 header parsing. Optional (`0` or `1`) in v1; v1 senders set `0x00`. |
| `1` | `0x02` | Immutable | `FLAG_URGENT`: Reserved for Phase 3 multi-path routing. MUST be `0` in v1. |
| `2..6` | `0x7C` | Immutable | Reserved; MUST be `0` in v1. |
| `7` | `0x80` | Mutable | Reserved relay flag; MUST be `0` in v1. |

### 3.3 Versioning, Compatibility, and Rejection Rules

1. **For `version == 0x01`:**
   - Reject if `frame.size < 32`, `header_len != 32`, `frame.size != 32 + payload_len`, `payload_len == 0`, `reserved != 0x00`, or `(flags & 0xFE) != 0x00`.
   - Reject if `msg_type` is not `0x01` or `0x02`. (Specifically reject `0x00` and `0x80` `PUBLIC_SIGNED`.)
   - Reject if `ttl > 15`.
   - Reject if `frag_total == 0`, `frag_total > 32`, or `frag_index >= frag_total`.
   - Reject if `total_encrypted_len` is not in `{376, 568, 1080, 2104, 4152}`.
   - Reject if `payload_len > total_encrypted_len`, or if `frag_total == 1 && payload_len != total_encrypted_len`, or if `payload_len > CANONICAL_FRAG_PAYLOAD_BYTES`.
2. **For `version > 0x01` (Forward-Compatible Relay Rule):**
   - A v1 node **NEVER** attempts local delivery or decryption of `version > 0x01`.
   - A v1 relay MAY forward a newer-version frame **ONLY IF** all of the following hold:
     - `frame.size >= 32`
     - `(flags & 0x01) == 0x01` (`FLAG_FORWARD_COMPAT` set)
     - `32 <= header_len <= 64`
     - `frame.size == header_len + payload_len`
     - `1 <= payload_len <= 448` and `total_encrypted_len <= 4,608`
     - `1 <= frag_total <= 32` and `frag_index < frag_total`
     - `ttl <= 15` and `msg_type != 0x00` and `msg_type != 0x80`
     - `relay_expiry_sec` passes relay retention validation (§7.1).
   - When forwarding, the v1 relay decrements `ttl` (capped at `<= 6`) and preserves all other header bytes, extension bytes `[32..header_len)`, and `frag_payload` verbatim.
   - If any condition above fails, the v1 node MUST drop the frame (`UNSUPPORTED_VERSION`).
3. **For `version == 0x00`:** Always drop (`UNSUPPORTED_VERSION`).

---

## 4. Identity, Key IDs, and Contact Cards

### 4.1 Device Identity Key Material
Each OmniMesh device generates two independent long-term Curve25519/Edwards25519 key pairs via CSPRNG:
- **Signing key pair:** Ed25519 (`ed25519_sk` [32B seed / 64B expanded libsodium key], `ed25519_pk` [32B]).
- **Key agreement key pair:** X25519 (`x25519_sk` [32B], `x25519_pk` [32B]).
- Keeping Ed25519 and X25519 keys cryptographically separate avoids cross-protocol key reuse and simplifies Phase 8 independent key rotation.

### 4.2 Key Identifier (`key_id`)
Every identity key pair tuple has a deterministic 8-byte `key_id`:
```text
key_id = SHA-256("omnimesh.v1.keyid" || ed25519_pk [32B] || x25519_pk [32B])[0..8]
```
where `"omnimesh.v1.keyid"` is 17 ASCII bytes (no null terminator).

### 4.3 Contact Card URI and Verification Fingerprint
- **Static QR / Copy-Paste URI (Phase 1):**
  ```text
  omnimesh://c/v1/<Base64UrlNoPadding(ContactCard Protobuf bytes)>
  ```
- **Validation on import:**
  1. `card_version == 1`
  2. `1 <= display_name.utf8Bytes.size <= 64` (trimmed, no control chars)
  3. `ed25519_pk.size == 32`, `x25519_pk.size == 32`, `key_id.size == 8`
  4. `x25519_pk` is not all-zero (`0x00 * 32`)
  5. `key_id == deriveKeyId(ed25519_pk, x25519_pk)`
- **Safety Fingerprint (for out-of-band verification):**
  Compute:
  ```text
  fp_bytes = SHA-256("omnimesh.v1.fingerprint" || ed25519_pk [32B] || x25519_pk [32B])[0..15]
  ```
  Format the first 15 bytes (120 bits) as **30 uppercase hexadecimal characters** grouped in 6 blocks of 5 characters (`XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX`) — or equivalently **24 Base32/Crockford characters**; Phase 1 standardizes **6 groups of 5 uppercase hex chars** (`30` hex chars = 120 bits of collision resistance, unambiguous in fonts and easy to read aloud).
  Contacts start in `UNVERIFIED` state and move to `VERIFIED` only after the user confirms fingerprint comparison. If a known contact's `ed25519_pk`, `x25519_pk`, or `key_id` later changes, the contact transitions to `KEY_CHANGED` (clearing `VERIFIED`) and triggers a visible UI warning.

---

## 5. Cryptographic Construction (Vetted libsodium Composition)

### 5.1 Approved Primitives (libsodium 1.0.20)

| Operation | libsodium Function | Specification |
| --- | --- | --- |
| CSPRNG | `randombytes_buf` | OS CSPRNG for `msg_id`, `eph_sk`, identity keys |
| Signatures | `crypto_sign_ed25519_detached` / `crypto_sign_ed25519_verify_detached` | RFC 8032 Ed25519 |
| Ephemeral DH | `crypto_scalarmult_curve25519` / `crypto_scalarmult_curve25519_base` | RFC 7748 X25519 |
| Hash | `crypto_hash_sha256` | FIPS 180-4 SHA-256 |
| MAC / HKDF | `crypto_auth_hmacsha256` (32-byte key) | RFC 2104 / RFC 5869 HKDF-SHA256 |
| AEAD | `crypto_aead_xchacha20poly1305_ietf_encrypt` / `_decrypt` | `draft-irtf-cfrg-xchacha` (32B key, 24B nonce, 16B tag) |
| Constant-time compare | `sodium_memcmp` | Tag and MAC comparisons |
| Memory wipe | `sodium_memzero` | Ephemeral secrets, shared secrets, PRK, AEAD keys |

> **Why fixed 32-byte keys for HMAC-SHA256?** libsodium's one-shot `crypto_auth_hmacsha256` requires a 32-byte key. Because `HKDF_SALT` (32B SHA-256 digest), `PRK` (32B HMAC-SHA256 output), and `recipient_x25519_pk` (32B) are all **exact 32-byte keys**, every single HKDF and recipient-tag call uses standard RFC 5869 / RFC 2104 directly via libsodium's one-shot `crypto_auth_hmacsha256` with zero custom crypto code and bit-for-bit parity across JVM, Android, Python, and iOS `CryptoKit`.

### 5.2 Step 1 — Canonical Signed Bytes and Ed25519 Signature

1. Build `body_canonical_bytes`:
   - If `msg_type == 0x01` (`DIRECT_MESSAGE`):
     ```text
     body_canonical_bytes = uint32_be(len(text_utf8)) || text_utf8
                         || uint16_be(len(reply_to_utf8)) || reply_to_utf8
     ```
   - If `msg_type == 0x02` (`DELIVERY_RECEIPT`):
     ```text
     body_canonical_bytes = acked_msg_id [16B] || int64_be(received_at_ms)
     ```
2. Compute 32-byte `payload_hash`:
   ```text
   payload_hash = SHA-256("omnimesh.v1.payload" [19B] || msg_type [1B] || body_canonical_bytes)
   ```
3. Assemble the exact **194-byte** `canonical_signed_bytes`:

| Offset | Length | Field |
| ---: | ---: | --- |
| `0..15` | 16 | ASCII `"omnimesh.v1.sign"` |
| `16` | 1 | `protocol_version` (`0x01`) |
| `17` | 1 | `msg_type` (`0x01` or `0x02`) |
| `18..33` | 16 | `msg_id` |
| `34..65` | 32 | `sender_ed25519_pk` |
| `66..97` | 32 | `sender_x25519_pk` |
| `98..105` | 8 | `sender_key_id` |
| `106..137` | 32 | `recipient_ed25519_pk` |
| `138..145` | 8 | `recipient_key_id` |
| `146..153` | 8 | `created_at_ms` (`int64` BE) |
| `154..161` | 8 | `expires_at_ms` (`int64` BE) |
| `162..193` | 32 | `payload_hash` |

4. Sign:
   ```text
   signature [64B] = crypto_sign_ed25519_detached(canonical_signed_bytes, sender_ed25519_sk)
   ```
5. Populate `InnerMessage` (with `signature`) and serialize to `proto_bytes` using canonical tag-ordered Protobuf encoding (`1..12`). Verify `1 <= proto_bytes.size <= 4091`.

### 5.3 Step 2 — Conditional LZ4 Compression and Size-Bucket Padding

1. Attempt raw LZ4 block compression: `lz4_bytes = LZ4BlockCompress(proto_bytes)`.
2. Select codec:
   - If `lz4_bytes.size < proto_bytes.size`: set `codec_id = 0x01` (`LZ4_BLOCK`), `data = lz4_bytes`.
   - Else: set `codec_id = 0x00` (`NONE`), `data = proto_bytes`.
3. Select the smallest `bucket_size` in `{320, 512, 1024, 2048, 4096}` such that `5 + data.size <= bucket_size`. (If none fits, reject before sending: `PAYLOAD_TOO_LARGE`.)
4. Construct the **Plaintext Container** (exact length = `bucket_size`):

| Offset | Length | Field | Rule |
| ---: | ---: | --- | --- |
| `0` | 1 | `codec_id` | `0x00` = NONE, `0x01` = LZ4_BLOCK, `0x02` = reserved (zstd), others rejected |
| `1..2` | 2 | `data_len` (`uint16` BE) | `data.size`; must satisfy `1 <= data_len <= bucket_size - 5` |
| `3..4` | 2 | `uncompressed_len` (`uint16` BE) | `proto_bytes.size`; must satisfy `1 <= uncompressed_len <= 4091` |
| `5..5+data_len-1` | `data_len` | `data` | Raw Protobuf or raw LZ4 block |
| `5+data_len..bucket_size-1` | `bucket_size - 5 - data_len` | `padding` | All `0x00` bytes |

**Strict decoding checks (defense against LZ4 bombs and CVE-2025-12183 class flaws):**
- MUST use **safe, bounds-checked** LZ4 block decompression (`at.yawk.lz4:lz4-java` via `LZ4Factory.safeInstance().safeDecompressor()`). Never invoke `fastDecompressor()` or `sun.misc.Unsafe` paths on untrusted input.
- Verify `plaintext_container.size` is in `{320, 512, 1024, 2048, 4096}`.
- Verify all padding bytes are `0x00`.
- If `codec_id == 0x00`: verify `data_len == uncompressed_len`.
- If `codec_id == 0x01`: verify `data_len < uncompressed_len`, verify `uncompressed_len <= min(4091, data_len * 16)`, decompress into an exact `uncompressed_len`-byte buffer, and verify exact input consumption (`== data_len`) and exact output length (`== uncompressed_len`).

### 5.4 Step 3 — Ephemeral X25519, HKDF-SHA256, and XChaCha20-Poly1305 Encryption

1. Generate a fresh 32-byte ephemeral private key `eph_sk = randombytes_buf(32)` and compute `eph_pk = crypto_scalarmult_curve25519_base(eph_sk)`.
2. Compute Diffie-Hellman shared secret:
   ```text
   shared_secret [32B] = crypto_scalarmult_curve25519(eph_sk, recipient_x25519_pk)
   ```
   **MUST abort** if libsodium returns non-zero or if `shared_secret` is all-zero (`INVALID_EPHEMERAL_KEY`).
3. Derive AEAD key and 24-byte nonce via RFC 5869 HKDF-SHA256:
   ```text
   HKDF_SALT  [32B] = SHA-256("omnimesh.v1.envelope.hkdf.salt")
   prk        [32B] = HMAC-SHA256(key = HKDF_SALT, msg = shared_secret)
   kdf_ctx    [80B] = eph_pk [32B] || recipient_x25519_pk [32B] || msg_id [16B]
   aead_key   [32B] = HMAC-SHA256(key = prk, msg = "omnimesh.v1.envelope.aead.key"   [29B] || kdf_ctx || 0x01)
   aead_nonce [24B] = HMAC-SHA256(key = prk, msg = "omnimesh.v1.envelope.aead.nonce" [31B] || kdf_ctx || 0x01)[0..24]
   ```
   *(Unique ephemeral keypair + unique 128-bit `msg_id` per message guarantees every `(aead_key, aead_nonce)` pair is single-use while saving 24 bytes per message on the wire.)*
4. Compute per-message **blinded recipient tag** (8 bytes — unlinkable across messages to the same recipient):
   ```text
   recipient_tag [8B] = HMAC-SHA256(
       key = recipient_x25519_pk [32B],
       msg = "omnimesh.v1.rcpt" [16B] || msg_id [16B] || eph_pk [32B]
   )[0..8]
   ```
5. Compute `total_encrypted_len = 8 + 32 + bucket_size + 16 = bucket_size + 56` and `relay_expiry_sec = ceil(expires_at_ms / 3_600_000) * 3600`.
6. Assemble the exact **81-byte** `aead_aad`:

| Offset | Length | Field |
| ---: | ---: | --- |
| `0..15` | 16 | ASCII `"omnimesh.v1.aead"` |
| `16` | 1 | `version` (`0x01`) |
| `17` | 1 | `msg_type` (`0x01` or `0x02`) |
| `18` | 1 | `immutable_flags` (`flags & 0x7F`) |
| `19..34` | 16 | `msg_id` |
| `35..38` | 4 | `relay_expiry_sec` (`uint32` BE) |
| `39..40` | 2 | `total_encrypted_len` (`uint16` BE) |
| `41..48` | 8 | `recipient_tag` |
| `49..80` | 32 | `eph_pk` |

7. Encrypt:
   ```text
   ciphertext_and_tag [bucket_size + 16] = crypto_aead_xchacha20poly1305_ietf_encrypt(
       message = plaintext_container,
       aad     = aead_aad,
       nonce   = aead_nonce,
       key     = aead_key
   )
   ```
8. Assemble the **Encrypted Payload Blob** (length `total_encrypted_len`):
   ```text
   encrypted_blob = recipient_tag [8B] || eph_pk [32B] || ciphertext_and_tag [bucket_size + 16B]
   ```
9. Zeroize `eph_sk`, `shared_secret`, `prk`, `aead_key`, `aead_nonce`, and `plaintext_container` immediately.

### 5.5 Receiver Key Selection and Decryption Validation Order

When a recipient completes reassembly of `encrypted_blob`:
1. Verify `encrypted_blob.size == total_encrypted_len` and `total_encrypted_len ∈ {376, 568, 1080, 2104, 4152}`.
2. Slice `recipient_tag = encrypted_blob[0..8]` and `eph_pk = encrypted_blob[8..40]`. Reject immediately if `eph_pk` is all-zero (`INVALID_EPHEMERAL_KEY`).
3. Fetch all local active and grace-period X25519 keys from `KeyStore.listDecryptionKeys()` (1 key in Phase 1; supports multiple keys for Phase 8 rotation).
4. For each candidate key `k`, compute `expected_tag = HMAC-SHA256(k.x25519PublicKey, "omnimesh.v1.rcpt" || msg_id || eph_pk)[0..8]` and compare with `recipient_tag` using `sodium_memcmp`.
5. If **no** local key matches, stop processing locally (not addressed to us — zero X25519 work spent on relayed traffic).
6. For each matching key `k`:
   - Compute `shared_secret = X25519(k.x25519PrivateKey, eph_pk)` (reject error/all-zero).
   - Derive `aead_key`, `aead_nonce`, and reconstruct 81-byte `aead_aad`.
   - Decrypt with `crypto_aead_xchacha20poly1305_ietf_decrypt`. If authentication fails → discard reassembly buffer (`AEAD_AUTH_FAILED`) and do **NOT** mark `msg_id` delivered (prevents poisoned-fragment DoS).
   - Validate Plaintext Container & safe LZ4 decompress (§5.3).
   - Decode `InnerMessage` Protobuf and verify ALL cross-layer invariants:
     - `inner.protocol_version == outer.version`
     - `inner.msg_id == outer.msg_id`
     - `inner.recipient_ed25519_pk == localIdentity.ed25519PublicKey`
     - `inner.recipient_key_id == k.keyId`
     - `inner.sender_key_id == deriveKeyId(inner.sender_ed25519_pk, inner.sender_x25519_pk)`
     - `outer.msg_type` matches `inner.body` oneof
     - `inner.expires_at_ms > inner.created_at_ms`
     - `inner.created_at_ms <= local_now_ms + CLOCK_SKEW_GRACE_MS`
     - `inner.expires_at_ms + CLOCK_SKEW_GRACE_MS >= local_now_ms`
     - `outer.relay_expiry_sec == ceil(inner.expires_at_ms / 3_600_000) * 3600`
   - Recompute 194-byte `canonical_signed_bytes` and verify Ed25519 `inner.signature` against `inner.sender_ed25519_pk`. Reject on failure (`INVALID_SIGNATURE`).
   - Apply contact & trust checks:
     - If sender is **blocked**: silently drop, no receipt.
     - If sender is **unknown**: store `DIRECT_MESSAGE` in Message Requests (`UNKNOWN_REQUEST`), do **not** auto-send a receipt.
     - If known contact's key changed: downgrade to `KEY_CHANGED` (clearing `VERIFIED`), warn user.
   - Atomically persist delivered message (or apply `DELIVERY_RECEIPT` transition) + persist `DeliveredMarker(msg_id, expires_at_ms)` + remove partial reassembly state.

---

## 6. Fragmentation, Deduplication, and Reassembly

### 6.1 Sender Canonical Fragmentation
1. Slice `encrypted_blob` into contiguous chunks of `CANONICAL_FRAG_PAYLOAD_BYTES` (final chunk may be shorter, `>= 1` byte).
2. `frag_total = ceil(encrypted_blob.size / CANONICAL_FRAG_PAYLOAD_BYTES)`.
3. For each `frag_index` in `0 until frag_total`, build the 32-byte header with identical immutable fields and `ttl = DEFAULT_TTL (7)`.
4. Persist all serialized fragments in `QueueStore` **before** attempting any send (save-before-send invariant).
5. **Never re-fragment** an existing `msg_id` across Phase 1 transports; BLE and Nostr carry the exact same fragments so `(msg_id, frag_index)` deduplication is globally consistent across transports.

### 6.2 Deduplication and Conflicting Fragment Detection
Relays and recipients deduplicate using the composite key `(msg_id [16B], frag_index [1B])`.

To compare fragment content **independently of relay-mutable header fields** (`ttl` and mutable flag bit 7), compute:
```text
content_digest [16B] = SHA-256(
    version [1B] || header_len [1B] || msg_type [1B] || (flags & 0x7F) [1B]
    || frag_index [1B] || frag_total [1B] || reserved [1B]
    || msg_id [16B] || relay_expiry_sec [4B] || payload_len [2B] || total_encrypted_len [2B]
    || header_ext || frag_payload
)[0..16]
```
*(All immutable bytes of the frame — `ttl` and mutable flag bit 7 are explicitly excluded.)*

**Lookup algorithm on frame arrival:**
1. If `MessageStore.hasDeliveredMarker(msg_id)` is true: drop immediately (late fragment after verified delivery).
2. Look up `(msg_id, frag_index)` in `SeenCache`:
   - **Not present:** insert `(msg_id, frag_index) -> content_digest` with computed expiry (§7.1); proceed to local reassembly and/or relay evaluation.
   - **Present and `stored.content_digest == content_digest` (constant-time):** benign duplicate (e.g., arrived via both BLE and Nostr); drop silently without re-relaying.
   - **Present and `stored.content_digest != content_digest`:** **CONFLICTING FRAGMENT**! Drop the incoming frame immediately, increment the conflict telemetry/security counter, flag the conflict event (`CONFLICTING_FRAGMENT`), and apply neighbor rate-limit penalty.

### 6.3 Reassembly Buffers and Bounds
- Track incomplete messages by `msg_id` with:
  - Fixed header invariants `(version, msg_type, immutable_flags, frag_total, relay_expiry_sec, total_encrypted_len)` locked by the first accepted fragment; any subsequent fragment for `msg_id` disagreeing on these invariants is rejected (`CONFLICTING_FRAGMENT`).
  - Receipt bitmap (`uint32` bitmask for `frag_total <= 32`) + stored fragment payloads persisted via `MessageStore` partial-fragment storage so partial messages survive restarts.
- **Resource bounds:**
  - Max `8` incomplete messages per source neighbor (`MAX_INCOMPLETE_PER_NEIGHBOR = 8`).
  - Max `64` total incomplete messages across all peers (evict oldest incomplete assembly if full).
  - Reassembly timeout: `10 minutes` (`600,000` ms) from first fragment arrival; expired partial assemblies are purged on timer and on restart.
- When `popcount(bitmap) == frag_total`:
  - Verify `sum(frag[i].size) == total_encrypted_len`.
  - Concatenate `frag[0] || ... || frag[frag_total - 1]` and invoke §5.5 decryption/verification.

---

## 7. Opaque Relay Retention, Routing, Retries, and Receipts

### 7.1 Resolving Opaque Relay Retention vs. Inner Signed Expiry
Relays cannot decrypt `InnerMessage.expires_at_ms`. OmniMesh resolves bounded relay retention through **dual-bound expiry**:

1. **Coarse Header Hint (`relay_expiry_sec`):**
   - Sender sets `relay_expiry_sec = ceil(inner.expires_at_ms / 3_600_000) * 3600` (1-hour granularity hides exact send/expiry seconds while remaining tamper-evident via AEAD AAD).
2. **Untrusted-Header Cap on Opaque Relays:**
   - Every relay computes an upper bound independent of attacker-inflated headers:
     ```text
     transport_max_sec = 86_400   // 24h for Phase 1 BLE/Nostr (604_800 = 7d for Phase 2 Sneakernet)
     if (relay_expiry_sec + 300 < local_wall_sec) -> DROP (EXPIRED)
     remaining_hint_sec = clamp(relay_expiry_sec - local_wall_sec, 0, transport_max_sec)
     effective_expiry_monotonic_ms = local_monotonic_ms + (remaining_hint_sec + 300) * 1000
     ```
   - `SeenCache` and relay forward queues retain entries ONLY until `min(effective_expiry_monotonic_ms, local_monotonic_ms + transport_max_sec * 1000)` and are hard-capped at `10,000` `SeenCache` entries and `512` queued relay frames (`~256 KB` max relay queue).
   - **Replay immunity after `SeenCache` pruning:** Once `SeenCache` expires an entry after `relay_expiry_sec + 5 min`, any replay of that frame has `relay_expiry_sec` in the past and is rejected immediately by relays (and by recipients via the signed inner `expires_at_ms`).
3. **Authoritative Recipient Check:**
   - Recipients always validate the Ed25519-signed `inner.expires_at_ms` and reject mismatched `relay_expiry_sec` headers (§5.5).

### 7.2 Phase 1 Controlled Flooding & Hop Limits
- **Eligibility:** Router only considers transports that are enabled by user policy AND currently `isAvailable == true`. **Internet (`internet-nostr`) is NEVER eligible unless the user explicitly enabled Internet Mode.**
- **Relay rules for a non-duplicate valid frame:**
  1. If `incoming.ttl == 0`: process locally only; **never** relay.
  2. If `incoming.ttl > 0`: compute `next_ttl = min(incoming.ttl - 1, 6)`. If `next_ttl == 0`? Wait — clarity check:
     - Sender transmits with `ttl = 7` (hop 1).
     - Relay 1 receives `ttl = 7`, decrements to `6`, transmits (hop 2).
     - ...
     - Relay 6 receives `ttl = 2`, decrements to `1`, transmits (hop 7).
     - Final recipient receives `ttl = 1`, decrements to `0` → does **not** forward!
     - **Rule:** Relay **only if `incoming.ttl >= 2`** (so `next_ttl = min(incoming.ttl - 1, 6)` is always `>= 1` on the wire! A frame with `ttl == 1` is on its final hop and is processed locally only; a frame with `ttl == 0` is also local-only and never transmitted by compliant nodes).
  3. **Origin loop suppression:** Never echo a relayed frame back to the exact `fromPeer` it arrived from.
  4. **Internet bridge boundary:** A frame received over BLE is forwarded to `internet-nostr` **ONLY** when `InternetMode == BRIDGE` AND bridge rate/battery/size budgets allow it. A frame received over `internet-nostr` is forwarded to BLE **ONLY** when `InternetMode == BRIDGE` (and not already locally delivered to this device as its sole recipient).

### 7.3 Outbound Queue Retries (Save-Before-Send + Event-Driven Backoff)
- **Trigger sources:**
  1. **Immediate event-driven triggers:** new message queued, new peer connected (`connectedPeers` grows), transport becomes available (`isAvailable` flips `false -> true`), or app restarts with pending queue entries.
  2. **Backstop timer with exponential backoff + jitter:**
     - Base delay: `5 s`, multiplier: `2x`, cap: `15 min` (`900 s`), uniform jitter: `±25%`.
     - Reset attempt backoff to `5 s` when a new peer/transport availability event occurs (throttled to at most once per `2 s` per queue item).
- **Termination:** Stop retrying when `DELIVERED_CONFIRMED` is received OR `local_now_ms > expires_at_ms` (transition to `EXPIRED`).
- **Delivery states surfaced to UI (aligned with `MessagingService.DeliveryState`):**
  - `QUEUED` — persisted locally; eligible local or opted-in routes exist or are discovering, no full send completed yet.
  - `WAITING_INTERNET_OFF` — persisted locally while `InternetMode == OFF` and zero eligible local peers are currently connected (UI renders *"Waiting: internet mode is off"*; transitions back to `QUEUED` immediately when a local peer connects or Internet Mode turns on).
  - `SENT` — all fragments have been transmitted at least once on a specified transport, awaiting a verified `DELIVERY_RECEIPT`.
  - `SENT_UNCONFIRMED` — transitions from `SENT` when either (a) the transport is one-way (`TransportCost.isOneWay == true`, e.g., Phase 2 Sneakernet / Phase 6 radio), or (b) `RECEIPT_WAIT_UNCONFIRMED_MS` (`60,000` ms / 60 s) elapse after transmission without receiving a verified `DELIVERY_RECEIPT` (background retries continue until `expires_at_ms` or `DELIVERED_CONFIRMED`).
  - `DELIVERED_CONFIRMED` — sticky terminal state reached **only** after verifying a recipient-signed, sender-encrypted `DELIVERY_RECEIPT` for this `msg_id`.
  - `EXPIRED` — message expiry elapsed before confirmed delivery.

### 7.4 Signed Delivery Receipts
- Upon verifying and persisting a `DIRECT_MESSAGE` from a **known (non-blocked, non-request)** contact, the recipient creates a `DELIVERY_RECEIPT` (`msg_type = 0x02`) with a fresh `msg_id`, `acked_msg_id = original.msg_id`, `received_at_ms = now`, and `expires_at_ms = min(now + 24h, original.expires_at_ms + 6h)` (at least 6h window for receipt return).
- The receipt goes through the exact same sign → compress → pad → encrypt → fragment → save-before-send pipeline, encrypted to `original.sender_x25519_pk`.
- Receipts **never** trigger receipts of receipts.
- Sender transitions message state to `DELIVERED_CONFIRMED` **only** when the decrypted receipt's Ed25519 signature verifies against the exact recipient public key to whom `acked_msg_id` was originally addressed.

---

## 8. Nostr Internet Transport Framing and Discovery (Phase 1)

### 8.1 Event Structure (NIP-01 + NIP-40)
Each OmniMesh Wire Frame published over Nostr is wrapped in a standard NIP-01 signed event:
- **`kind`:** `4949` (NIP-01 regular stored event kind so relays retain offline messages).
- **`pubkey` / `sig`:** Fresh **throwaway** secp256k1 key pair generated per event (signed via BIP-340 Schnorr, completely separate from the OmniMesh Ed25519/X25519 identity; private key zeroized immediately after signing).
- **`created_at`:** `floor(now_sec) - uniform_int(0, 300)` (up to 5 minutes backward jitter to reduce send-time correlation while staying inside relay clock acceptance windows).
- **`content`:** `Base64UrlNoPadding(wire_frame_bytes)` (max `640` ASCII chars for a `480`-byte frame).
- **`tags`:**
  - `["expiration", "<relay_expiry_sec>"]` (NIP-40 relay expiration hint).
  - **Discovery tag (`#t`):**
    - **Own-message send** (sender knows `recipient_x25519_pk`):
      ```text
      day_bucket = floor(utc_epoch_sec / 86_400)
      mailbox_tag = "om1-m-" + HexLower(HMAC-SHA256(
          key = recipient_x25519_pk [32B],
          msg = "omnimesh.v1.nostr.mailbox" [25B] || uint64_be(day_bucket)
      )[0..16])
      ```
      Tag added: `["t", "<mailbox_tag>"]`.
      *(Rotates daily; unlinkable across days by relays; cannot be reversed to recover `recipient_x25519_pk`.)*
    - **Bridge-mode relay of third-party opaque BLE frame** (bridge does NOT know `recipient_x25519_pk`):
      Tag added: `["t", "om1-bridge"]`.

### 8.2 Subscription Filters by Internet Mode

| Mode | Sockets / Subscriptions | Publishes | Subscribes To |
| --- | --- | --- | --- |
| `OFF` (default) | **None** (0 sockets, 0 DNS, 0 subscriptions) | Never | Never |
| `OWN_MESSAGES` | User's relay list | Own messages & receipts tagged with recipient's daily `mailbox_tag` | `{"kinds": [4949], "#t": [my_mailbox(day-1), my_mailbox(day), my_mailbox(day+1)], "since": now - 86400}` |
| `BRIDGE` | User's relay list | Own messages (`mailbox_tag`) + bridged third-party BLE frames (`om1-bridge`, rate/battery/size capped) | Own 3-day `mailbox_tag` filter **PLUS** `{"kinds": [4949], "#t": ["om1-bridge"], "since": now - 3600, "limit": 200}` |

> **AB0.1 Privacy/Reach Trade-off Check:** Keeping BLE headers 100% per-message unlinkable means a bridge relaying an offline BLE frame to Nostr publishes it under `om1-bridge` (which other Bridge nodes pick up and re-inject into BLE). An `OWN_MESSAGES`-only recipient does not pull `om1-bridge` to avoid downloading third-party traffic. During **AB0.1**, confirm with Person B whether this clean separation is desired for Phase 1, or whether an optional daily mailbox hint in a header extension is needed for direct `Offline -> BLE -> Bridge -> Nostr -> Own-Message` reach without a second bridge.

### 8.3 Bridge Abuse & Battery Limits
When `InternetMode == BRIDGE`:
- Pause third-party bridging if battery `< 20%` and device is not charging.
- Max `10` bridged frames/minute (burst `20`), max `480` bytes/frame, max `512 KB/hour` bridged traffic.
- Own messages remain prioritized over bridged third-party traffic.

### 8.4 Immediate Shutdown Semantics
Switching `InternetMode` to `OFF` MUST:
1. Immediately remove `internet-nostr` from router-eligible transports (blocks own sends, receipts, and queued/relayed fragments).
2. Send `CLOSE` for active subscriptions (best-effort, non-blocking) and immediately terminate all WebSocket connections and cancel reconnect timers within `<= 250 ms`.
3. Preserve all pending entries in `QueueStore` for local BLE delivery.

---

## 9. Measurable Abuse, Spam, and Validation Bounds (For AB0.1 Review)

| Threat / Vector | Normative Bound | Enforcement Layer |
| --- | --- | --- |
| Oversized frame / memory exhaustion | `frame.size <= 480` B; `total_encrypted_len <= 4,152` B | Transport + Envelope Parser |
| Decompression bomb | `uncompressed_len <= 4,091` B; `ratio <= 16x`; safe LZ4 only | Crypto/Container Decoder |
| Neighbor message flood | `10` msgs/min/neighbor, burst `20` (token bucket) | Router / Ingress Guard |
| Fragment relay flood | `5` frags/sec/neighbor, `20` frags/sec global | Router / Relay Guard |
| Incomplete reassembly DoS | `8` active assemblies/neighbor, `64` global, `10 min` timeout | Reassembly Store |
| Seen cache growth DoS | `10,000` entries hard cap + dual-bound expiry eviction | `SeenCache` |
| Conflicting fragment attack | Drop + flag on digest mismatch; penalize neighbor bucket; never mark delivered on AEAD failure | `SeenCache` + Reassembly |
| Replay after expiry | Reject `relay_expiry_sec + 5m < now` at relay; reject signed `expires_at_ms + 5m < now` at recipient | Relay + Core Verifier |
| Unknown sender spam / oracle | Isolate unknown senders in Message Requests; **never** send delivery receipts to unknown or blocked senders | Core + ContactStore |

---

## 10. Open Items for AB0.1 Joint Review with Person B

1. **BLE MTU vs. `CANONICAL_FRAG_PAYLOAD_BYTES`:** Confirm `448` B (480 B frame, 1-frame short messages) vs. `200` B (232 B frame) based on **B0.1** physical phone BLE spike results.
2. **Nostr Bridge-to-Own-Message Reachability:** Confirm the §8.2 trade-off (strict BLE per-message unlinkability with `om1-bridge` pool vs. carrying a coarse daily mailbox hint).
3. **Default Nostr Relay List:** Agree on the initial editable seed relay list (and local mock relay setup for CI/Phase 1 testing).
4. **Protocol Constants Sign-Off:** Jointly approve all bounds in §2 and §9 before freezing in **AB0.2**.
