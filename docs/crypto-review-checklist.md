# OmniMesh Cryptographic & Security Review Checklist (Phase 8 Pre-Audit Packet)

> **Owner:** Person A (Core and data)  
> **Audit Status:** **UNAUDITED / EXPERIMENTAL.** Until an independent third-party cryptographic and protocol audit completes and all Critical/High findings are closed, OmniMesh MUST be labeled experimental and unaudited ([SECURITY.md](../SECURITY.md)).  
> **Purpose:** Maps every cryptographic primitive, vetted library, key-handling path, wipe invariant, and threat-model entry (`T-01`..`T-25`) to exact source files and automated tests to streamline both the Phase 1 joint cross-review (`AB1.1`) and the Phase 8 external security audit.

---

## 1. Cryptographic Primitives & Vetted Dependencies

| Function | Algorithm / Construction | Library & Version | Source Location |
| --- | --- | --- | --- |
| CSPRNG | `randombytes_buf` | libsodium `1.0.20` (`lazysodium-android:5.2.0` / `lazysodium-java:5.2.0`) | `LazySodiumAndroidBackend.kt`, `LazySodiumJvmBackend.kt` |
| Identity Signing | Ed25519 detached (`crypto_sign_detached`) | libsodium `1.0.20` | `ProtocolCrypto.kt`, `EnvelopeProcessor.kt` |
| Key Agreement | Ephemeral-Static X25519 (`crypto_scalarmult`) + all-zero low-order rejection | libsodium `1.0.20` | `ProtocolCrypto.kt`, `EnvelopeProcessor.kt` |
| Key Derivation | RFC 5869 HKDF-SHA256 via libsodium `crypto_auth_hmacsha256` | libsodium `1.0.20` | `ProtocolCrypto.kt` |
| Envelope AEAD | XChaCha20-Poly1305 IETF (32B key, 24B derived nonce, 81B AAD) | libsodium `1.0.20` | `EnvelopeProcessor.kt` |
| Live Link AEAD (Phase 3) | `Noise_XX_25519_ChaChaPoly_SHA256` (IETF ChaCha20-Poly1305, 12B counter nonce) | libsodium `1.0.20` | `NoiseXxSession.kt` |
| Nostr Event Signing | BIP-340 Schnorr over secp256k1 with fresh throwaway key per event | `fr.acinq.secp256k1:secp256k1-kmp:0.22.0` | `NostrEventCodec.kt` |
| Safe Compression | Raw LZ4 block via **`LZ4Factory.safeInstance().safeDecompressor()` ONLY** (CVE-2025-12183 immune) | `at.yawk.lz4:lz4-java:1.14.1` | `PlaintextContainerCodec.kt` |
| Local DB Encryption | SQLCipher AES-256-CBC + HMAC-SHA512, random 32B key zeroized after factory init | `net.zetetic:sqlcipher-android:4.20.0@aar` + Room `2.8.5` | `OmniMeshDatabase.kt` |
| Hardware Key Wrapping | Direct `AndroidKeyStore` AES-256-GCM (StrongBox API 28+ with TEE fallback; no deprecated `security-crypto`) | Android Framework `KeyGenParameterSpec` | `AndroidKeyStoreManager.kt` |

---

## 2. Cryptographic & Implementation Invariants Checklist

| # | Security Invariant | Implementation Path | Automated Verification |
| --- | --- | --- | --- |
| `C-01` | Zero custom/hand-rolled crypto primitives | `CryptoBackend.kt`, `LazySodiumAndroidBackend.kt`, `LazySodiumJvmBackend.kt` | `GoldenVectorsAndCoreTest` (RFC A.2/A.3.1 + `GV-01..06`) |
| `C-02` | Sender identity (`ed25519_pk`, `x25519_pk`, `key_id`, `signature`) hidden inside AEAD ciphertext | `EnvelopeProcessor.kt`, `WireFrameCodec.kt` | `GoldenVectorsAndCoreTest`, `SimulatorScenariosTest` (opaque relay B) |
| `C-03` | Per-message blinded `recipient_tag = HMAC-SHA256(rcpt_x_pk, msg_id || eph_pk)[0..16]` with constant-time compare | `ProtocolCrypto.kt`, `EnvelopeProcessor.kt` | `GoldenVectorsAndCoreTest` (`GV-01`, `NEG-02`) |
| `C-04` | All immutable outer header fields authenticated in 81-byte AEAD AAD | `WireFrameCodec.kt`, `EnvelopeProcessor.kt` | `GoldenVectorsAndCoreTest` (`NEG-01`, `NEG-04`) |
| `C-05` | Low-order / all-zero X25519 public keys and shared secrets rejected | `ProtocolCrypto.kt`, `LazySodium*Backend.kt`, `NoiseXxSession.kt`, `ContactCardUriCodec` | `GoldenVectorsAndCoreTest` (`NEG-09`) |
| `C-06` | Constant-time equality (`MessageDigest.isEqual`) on MACs, tags, and fingerprint checks | `LazySodium*Backend.kt`, `CoreMessagingService.kt`, `EnvelopeProcessor.kt` | `GoldenVectorsAndCoreTest`, `SecurityAndFuzzingTest` |
| `C-07` | Secret key & plaintext buffers zeroized in `finally` blocks after use (`ed25519Seed`, `rawKey`, `sharedSecret`, `aeadKey`, Noise keys) | `AndroidKeyStoreManager.kt`, `OmniMeshDatabase.kt`, `EnvelopeProcessor.kt`, `NoiseXxSession.kt` | Code review (`AB1.1` / Phase 8 audit) |
| `C-08` | Safe LZ4 decompression only (`<= 4,091` B uncompressed, `<= 16x` ratio, strict zero-byte padding verification) | `PlaintextContainerCodec.kt` | `GoldenVectorsAndCoreTest` (`NEG-07`, `NEG-08`), `SecurityAndFuzzingTest` |
| `C-09` | Key-first Panic Wipe deletes Android Keystore master key BEFORE closing DB and deleting files + crash recovery on restart | `AndroidKeyStoreManager.kt`, `AndroidPanicWipeCoordinator`, `AndroidDataLayerFactory.kt`, `CoreMessagingService.kt` | `AndroidPersistenceAndWipeTest`, `SecurityAndFuzzingTest` |
| `C-10` | `InternetMode.OFF` guarantees zero sockets, zero DNS, zero sends/receives; immediate shutdown on `OFF` or auto-off expiry | `MeshRouter.kt`, `OutboundTransportDispatcher.kt`, `NostrTransport.kt`, `CoreMessagingService.kt` | `NostrTransportConformanceTest` (`TC-11`), `SecurityAndFuzzingTest` |
| `C-11` | Amateur-radio public mode (`0x80`) strictly rejects encrypted payloads on TX and RX | `AmateurRadioPublicCodec.kt` | `Phases2To8CoreTest`, `SecurityAndFuzzingTest` |
| `C-12` | Dual-signed key rotation (`KeyRotationStatement`) rejects forged/expired transitions and persists retired X25519 keys across restart | `KeyRotationManager.kt`, `AndroidKeyStoreManager.kt` | `Phases2To8CoreTest`, `AndroidPersistenceAndWipeTest` |

---

## 3. Threat Model Traceability (`T-01`..`T-25`)

| Threat IDs | Surface | Code Controls | Verification Status |
| --- | --- | --- | --- |
| `T-01`..`T-06` | Wire confidentiality, AAD integrity, HKDF/nonce uniqueness, LZ4 safety, replay protection, static-key v1 disclosure | `EnvelopeProcessor.kt`, `WireFrameCodec.kt`, `PlaintextContainerCodec.kt`, `ProtocolCrypto.kt`, `RoomMessageStore` (`DeliveredMarker`) | Verified (`GoldenVectorsAndCoreTest`, `SecurityAndFuzzingTest`, `verify_vectors.py`) |
| `T-07`..`T-09` | Fragment conflict DoS, bounded relay/partial storage, anti-oracle receipt suppression for unknown/blocked senders | `MeshRouter.kt`, `RateLimiter.kt`, `RoomMessageStore`, `RoomQueueStore`, `RoomSeenCache` | Verified (`GoldenVectorsAndCoreTest`, `SecurityAndFuzzingTest`, `AndroidPersistenceAndWipeTest`) |
| `T-10` | MITM contact key substitution & `KEY_CHANGED` alert | `CoreMessagingService.kt`, `ContactCardUriCodec`, `NfcContactPayloadCodec`, `KeyRotationManager.kt` | Verified (`GoldenVectorsAndCoreTest`, `SecurityAndFuzzingTest`, `Phases2To8CoreTest`) |
| `T-11`..`T-13` | Backup exclusion, SQLCipher/Keystore wrapping, key-first panic wipe, save-before-send restart durability | `AndroidManifest.xml`, `OmniMeshDatabase.kt`, `AndroidKeyStoreManager.kt`, `AndroidDataLayerFactory.kt`, `RoomStores.kt` | Verified (`MainActivityRobolectricTest`, `AndroidPersistenceAndWipeTest`, `SimulatorScenariosTest`) |
| `T-14`..`T-16` | Zero background internet leaks, throwaway Nostr keys & daily HMAC mailbox tags, bridge opt-in/battery/budget caps | `NostrEventCodec.kt`, `NostrTransport.kt`, `OutboundTransportDispatcher.kt`, `RateLimiter.kt` | Verified (`NostrTransportConformanceTest`, `SecurityAndFuzzingTest`) |
| `T-17`..`T-25` | BLE RPA rotation, Android 12+ `neverForLocation`, GATT DoS, OEM Doze, lockscreen privacy, red alert UI, 3s wipe UX | Person B modules (`:transports:ble-mesh`, `app-android` UI/Service) + joint contracts | Manifest/theme verified in `B0.2`; physical BLE & UI acceptance pending Person B (`B0.1`, `B1.1`–`B1.4`, `AB1.2`) |

---

## 4. Auditor Hand-Off & Known v1 Limitations to Review First

1. **Static Recipient X25519 Key in Offline Store-and-Forward:** Phase 1 delayed envelopes provide sender confidentiality and forward secrecy against *sender* compromise (fresh ephemeral sender key per message), but do not provide post-compromise forward secrecy if a *recipient's* long-term static X25519 private key is later extracted. Live links upgrade to `Noise_XX_25519_ChaChaPoly_SHA256` (Phase 3) and long-term keys rotate via `KeyRotationManager` (Phase 8).
2. **Nostr Metadata & Bridge Tagging:** Public relays observe client IP addresses, connection timing, same-day mailbox tag correlation (`om1-m-<hmac>`), and shared bridge tag (`om1-bridge`). Explicit first-use & bridge disclosures are enforced in `CoreMessagingService` (`DisclosureRequired`).
3. **JVM/Kotlin Zeroization Caveat:** `ByteArray.fill(0)` clears mutable byte buffers promptly in `finally` blocks, but JVM GC heap copies cannot be pinned without off-heap native memory. Hardware Keystore wrapping (`AndroidKeyStore`) and key-first destruction remain the primary defense against offline extraction.
4. **External Audit Scope Before Public Release:**
   - Independent review of `protocol-spec.md`, `EnvelopeProcessor.kt`, `NoiseXxSession.kt`, `KeyRotationManager.kt`, `NostrEventCodec.kt`, `AndroidKeyStoreManager.kt`, and `OmniMeshDatabase.kt`.
   - Extended long-duration fuzzing (e.g., Jazzer/libFuzzer harness wrapping the Kotest fuzz targets in `SecurityAndFuzzingTest`).
   - Physical-device forensic verification of Android Panic Wipe on Android 8, 12, and 16 hardware.
