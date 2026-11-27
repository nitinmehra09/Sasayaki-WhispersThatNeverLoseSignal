# Core Sharing Architecture (Android & iOS) and Protocol v1 Freeze Checklist

> **Owner:** Person A (Core and data) — Phase 3 Deliverable  
> **Scope:** Evaluates Kotlin Multiplatform (KMP) vs. independent Swift port for `:core`, defines the Protocol v1 freeze criteria at the end of Phase 3, and establishes cross-platform golden-vector conformance verification for future iOS development.

---

## 1. Core Purity Status (Verified Today)

`:core` is already architected as a pure-Kotlin library (`org.jetbrains.kotlin.jvm`) with **zero** Android SDK dependencies:
- **Automated Guard:** `CorePurityTest` scans every source file under `core/src/main/kotlin` and fails the build if any `android.*` or `androidx.*` import appears.
- **Abstracted Platform Seams:**
  - `CryptoBackend` (`com.omnimesh.core.crypto`) — implemented on JVM/desktop via `LazySodiumJvmBackend` (`:simulator`), on Android via `LazySodiumAndroidBackend` (`:app-android`), and cleanly implementable on iOS via `libsodium` C interop / `swift-sodium` / `CryptoKit`.
  - `KeyStore` (`com.omnimesh.core.crypto`) — implemented on Android via `AndroidKeyStoreManager` (direct `AndroidKeyStore` AES-256-GCM), and on iOS via Keychain (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` + Secure Enclave wrapping).
  - `MessageStore`, `QueueStore`, `SeenCache`, `ContactStore`, `SettingsStore` (`com.omnimesh.core.store`) — implemented on Android via Room + SQLCipher, and on iOS via GRDB + SQLCipher.
  - `Transport` & `NostrTransportControl` (`com.omnimesh.core.transport`) — isolates BLE (`CoreBluetooth` vs `BluetoothGatt`), Wi-Fi Direct / MultipeerConnectivity, NFC (`CoreNFC`), and Nostr WebSockets.

---

## 2. Core-Sharing Decision: KMP vs. Independent Swift Core

| Criterion | Option A: Kotlin Multiplatform (KMP) Shared `:core` (**Recommended**) | Option B: Independent Swift Re-Implementation of `:core` |
| --- | --- | --- |
| **Protocol & crypto parity** | Single authoritative implementation of wire framing, AEAD AAD, canonical Protobuf, DTN routing, abuse caps, `.omb`, LT fountain, Noise XX, and key rotation. Zero drift. | Every protocol edge case, error code, and rate-limit boundary must be re-implemented and re-audited in Swift. |
| **Migration effort from current `:core`** | **Low–Medium.** Replace the small set of `java.nio.ByteBuffer` / `java.util.Base64` / `java.util.concurrent.atomic` / `ByteArrayOutputStream` calls in `:core` with pure-Kotlin byte helpers + `kotlin.io.encoding.Base64` + `kotlinx-atomicfu`, and wrap `at.yawk.lz4` (JVM/Android) + C `lz4` (`expect`/`actual`) behind a 1-method `Lz4SafeCodec`. | **High.** Full rewrite of ~25 core files + full port of all unit, fuzz, and simulator tests. |
| **iOS interop ergonomics** | Export clean XCFramework via SKIE / Kotlin-Swift interop exposing `MessagingService` (async/await + `AsyncSequence` over `StateFlow`). | Native Swift types everywhere, zero Kotlin/Native runtime overhead (~2–4 MB). |
| **Security audit cost (Phase 8)** | **Single audit** covers Android + iOS core protocol & routing logic. | **Double audit** required across both Kotlin and Swift core engines. |

### Recommended Path (Aligned with Planning Decision #12)
1. **Default:** Migrate `:core` to **Kotlin Multiplatform (`commonMain` + `jvmMain` + `iosMain`)** at the start of iOS implementation, keeping native Swift for `CoreBluetooth`, `MultipeerConnectivity`, Keychain/Secure Enclave, and SwiftUI.
2. **Concrete KMP Pre-Migration Inventory (4 small JVM-only items currently in `:core`):**
   - `java.nio.ByteBuffer` / `java.io.ByteArrayOutputStream` -> pure Kotlin big-endian `ByteArray` read/write utility (~60 lines).
   - `java.util.Base64` in `ContactCardUriCodec` -> Kotlin stdlib `kotlin.io.encoding.Base64.UrlSafe`.
   - `java.util.concurrent.atomic.AtomicInteger` in `MeshRouter` -> `kotlinx.atomicfu` or mutex-guarded counter.
   - `net.jpountz.lz4` in `PlaintextContainerCodec` -> `expect object SafeLz4BlockCodec` (`at.yawk.lz4` `safeDecompressor()` on JVM/Android; bounded C `LZ4_decompress_safe` on iOS).
3. **Fallback:** If iOS packaging constraints later favor a standalone Swift core, the frozen Protocol v1 spec + expanded JSON golden vectors (§4) remain the mandatory cross-platform compatibility contract.

---

## 3. Protocol v1 Freeze Checklist (End of Phase 3 Gate)

Before declaring **OmniMesh Wire Protocol v1 Frozen** (no breaking wire-format changes in `version = 0x01`):

- [ ] **Phase 0 `AB0.2` Dual Approval Completed:** Person B's physical `B0.1` BLE spike confirms final `CANONICAL_FRAG_PAYLOAD_BYTES` (`448` B / `480` B frame vs `200` B / `232` B frame) and both contributors sign off all 5 contracts.
- [ ] **Golden Vectors Locked & Regenerated (if MTU adjusted):** `docs/vectors/phase0-golden-vectors.json` passes both `docs/vectors/verify_vectors.py` and `:core:test` (`GoldenVectorsAndCoreTest`) byte-for-byte.
- [ ] **Forward-Compatibility Verified:** Unknown `msg_type` frames with `version = 0x01` and `header_len >= 32` are relayed opaquely without crashing (`GV-05` + `NEG-04`).
- [ ] **Phase 2 & Phase 3 Extension Vectors Added:** Lock deterministic test vectors for:
  - `.omb` v1 signed container (`OmbBundleCodec`)
  - NFC NDEF RTD-URI contact payload (`NfcContactPayloadCodec`)
  - LT Fountain frame decoding (`FountainFrame`)
  - `Noise_XX_25519_ChaChaPoly_SHA256` handshake transcript hash (`NoiseXxSession`)
  - Dual-signed `KeyRotationStatement` (`KeyRotationManager`)
  - `PUBLIC_SIGNED (0x80)` amateur-radio frame (`AmateurRadioPublicCodec`)
- [ ] **Parser & Reassembly Fuzzing Clean:** Zero uncaught exceptions, zero OOMs, and bounded partial buffers across `WireFrameCodec`, `ProtoCodec`, `PlaintextContainerCodec`, `OmbBundleCodec`, `FountainFrame`, `TinyAudioFrameCodec`, `AmateurRadioPublicCodec`, `NfcContactPayloadCodec`, and `MeshRouter`.
- [ ] **Cross-Platform Interop Sign-Off:** Any second implementation (KMP iOS XCFramework or Swift port) passes 100% of positive (`GV-01..GV-05`) and negative (`NEG-01..NEG-10`) vectors plus bidirectional Android <-> iOS encrypted message + signed receipt exchange.

---

## 4. Cross-Platform Vector Verification Procedure (Android & iOS)

1. Treat [phase0-golden-vectors.json](vectors/phase0-golden-vectors.json) as the immutable compatibility oracle.
2. Run the independent Python verifier (`python docs/vectors/verify_vectors.py`) in CI on every protocol PR.
3. Run the JVM/Kotlin libsodium suite (`./gradlew :core:test`) verifying exact byte equality for:
   - RFC `draft-irtf-cfrg-xchacha` A.2 & A.3.1
   - HKDF salt, `key_id`, 120-bit fingerprint, and daily Nostr mailbox tag
   - `GV-01` (raw short chat), `GV-02` (LZ4-compressed chat), `GV-03` (multi-fragment chat), `GV-04` (signed delivery receipt), `GV-05` (unknown `msg_type` opaque relay)
   - `GV-06` negative corpus `NEG-01`..`NEG-10` (tampered AAD/ciphertext, wrong recipient, bad signature, expired, LZ4 bomb/ratio, non-zero padding, low-order X25519, conflicting fragment)
4. On iOS CI (`xcodebuild test`), load the exact same JSON fixture and assert identical outputs and error rejections before merging any iOS transport or crypto PR.
