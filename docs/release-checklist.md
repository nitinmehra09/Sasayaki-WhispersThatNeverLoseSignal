# OmniMesh Phase 8 — Hardening & Staged Release Checklist (Person A + Person B)

> **Status:** Software implementation across Phases 1–8 and all 8 transport gaps is wired and verified in automated/emulated tests on branch `integration/complete-all-transports` (100/100 tests, `ktlintCheck`, `detekt`, debug + R8 release APKs, golden vectors). **Project is NOT release-complete**: physical-device acceptance tests, hardware radio field tests, macOS/iOS verification, dual-contributor contract sign-off, and an independent third-party security audit remain pending. Do NOT ship to end users as production-ready until all unchecked gates below pass.

## 1. Pre-Release Security & Protocol Gates
- [ ] Protocol v1 formally frozen by both contributors (`AB0.2` dual sign-off + Phase 3 exit freeze; automated Kotest fuzzing over header parser and reassembly passes in `SecurityAndFuzzingTest`).
- [ ] Contact key rotation cross-reviewed by second contributor (`Phase 8` implemented in `KeyRotationManager`, `AndroidKeyStoreManager.rotateIdentityAndSignStatement`, Settings UI card, and verified in `BleLoraMixedRouteIntegrationTest`, awaiting peer review).
- [ ] Independent third-party cryptographic and protocol security audit completed and remediated.
  - Until audited, keep the **"Experimental and Unaudited"** notice prominent in onboarding, README, and release notes.
- [ ] Zero known critical vulnerabilities at release.

## 2. Live Transport & Hardware Acceptance Gates (NOT Satisfied by Unit Tests or Emulators)
- [ ] **Phase 0 / 1 — BLE Mesh (`B0.1` + `AB1.2`):** Three-phone airplane-mode BLE relay (`A -> B -> C`) verified across Android API 26–30, API 31–33, and API 34–36 (earlier 2-phone BLE direct delivery confirmed on `main` `e2de837`; 3-phone multi-hop relay & tier matrix still pending).
- [ ] **Phase 2 — Sneakernet (`.omb`):** Transfer a real exported `.omb` bundle between two offline physical Android phones via USB/SD/file share, verify signature & delivery into chat, and confirm reimport creates 0 duplicates (verified in isolated Robolectric test; physical 2-phone transfer pending).
- [ ] **Phase 2 — Animated QR:** Screen-to-camera live transfer using `AnimatedQrDisplayDialog` and `QrScannerActivity` (`MODE_FOUNTAIN_STREAM`) between two physical phones with missed frames confirming message delivery into chat (codec + controller verified under 33% drop; physical camera-to-screen test pending).
- [ ] **Phase 2 — NFC Contact Exchange:** Tap physical NDEF tag containing `omnimesh://c/v1/...` URI against Android device running `AndroidNfcContactReader` and verify automatic contact import with static QR fallback intact (Android `ACTION_NDEF_DISCOVERED` intent path verified in Robolectric; physical NFC tag tap pending).
- [ ] **Phase 3 — Wi-Fi Direct / Aware:** Real two-phone `WifiP2pManager` peer discovery + `WifiResumableClient`/`WifiResumableServer` file transfer with mid-transfer Wi-Fi disconnect, resume, and SHA-256 verification (loopback TCP 96 KB mid-transfer disconnect/resume + SHA-256 verified; physical 2-phone Wi-Fi Direct field test pending).
- [ ] **Phase 4 — Ultrasonic Audio:** Real speaker-to-microphone quiet-room payload transfer (`<= 50 B`) between two different physical Android phone models using `AndroidUltrasonicAudioModem` (44.1 kHz BFSK/Goertzel noisy PCM16 test verified; 2-model acoustic hardware test pending).
- [ ] **Phase 5 — LoRa / Meshtastic:** Real hardware BLE GATT / USB-OTG bridge to ESP32 Meshtastic nodes verifying encrypted message across physical `BLE -> LoRa (<= 200 B) -> BLE` route and 1 km range (4-node isolated `BLE -> LoRa -> BLE` integration test with Meshtastic protobuf + USB framing verified; physical ESP32 LoRa hardware test pending).
- [ ] **Phase 6 — Amateur Radio Audio (Receive-First):** Decode a real transmitted signed-only Bell 202 AFSK-1200 / KISS TNC frame over speaker/radio audio via `AndroidAcousticRadioModem` while preserving the amber `"PUBLIC, not encrypted"` warning, encrypted-frame rejection, and licensed transmit authorization (noisy PCM16 AFSK + KISS + encrypted rejection verified; real radio receiver test pending).
- [ ] **Phase 7 — Satellite Slow-Link:** Verify short message + signed receipt over a real constrained satellite/throttled link with BLE off and bridging paused (isolated local relay test with BLE off passed at 408 B profile + Standard 480 B regression; live throttled/satellite field check pending).
- [ ] **Phase 3 — iOS Interoperability:** Run `swift test` on macOS Xcode for `app-ios/` (including `OmniMeshWireHeader` v1 parser parity) and verify Android ↔ iOS BLE exchange on physical iPhone + Android hardware.

## 3. Device, Battery & Accessibility Verification (Person B)
- [ ] Battery drain per hour measured on physical phones with `BatteryDutyCyclePolicy` active (including `< 20%` unplugged bridge pause).
- [ ] TalkBack / screen-reader accessibility verified on Offline banner, Red Internet Mode banner, Amber Public Radio banner, and Panic Wipe countdown (state never relies on color alone; WCAG contrast verified in light and dark modes).
- [ ] Verified `android:allowBackup="false"`, `dataExtractionRules`, and key-first Panic Wipe on physical devices (automated `AndroidPersistenceAndWipeTest` and `RealAppIntegrationTest` pass; physical TEE/StrongBox check pending).

## 4. Staged Distribution Track
1. **Stage 1 — CI Debug Builds:** Automatic APK artifacts from `.github/workflows/ci.yml`.
2. **Stage 2 — Signed GitHub APKs + SHA-256 Checksums:** Run `.github/workflows/release-apk.yml` with signing keystore secrets (`OMNIMESH_KEYSTORE_PATH`, `OMNIMESH_KEYSTORE_PASSWORD`, `OMNIMESH_KEY_ALIAS`, `OMNIMESH_KEY_PASSWORD`) and publish `SHA256SUMS.txt`.
3. **Stage 3 — F-Droid Submission:** Confirm 100% FOSS dependencies, reproducible release APK build, and no proprietary Play Services dependency.
4. **Stage 4 — Google Play Internal / Closed Testing & Staged Rollout:** Complete encryption export-compliance declaration and background connected-device foreground-service policy disclosure.
5. **Stage 5 — iOS TestFlight:** Follow once `app-ios/` passes macOS `swift test`, Phase 3 golden-vector parity, and physical Android ↔ iOS BLE exchange.
