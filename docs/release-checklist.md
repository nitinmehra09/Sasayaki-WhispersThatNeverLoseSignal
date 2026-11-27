# OmniMesh Phase 8 — Hardening & Staged Release Checklist (Person B)

> **Status:** Pre-gate release scaffold prepared by Person B. Do NOT ship to end users as production-ready until Phase 1–8 gates and an independent security audit pass.

## 1. Pre-Release Security & Protocol Gates
- [ ] Protocol v1 frozen at Phase 3 exit with fuzzing over header parser and reassembly.
- [ ] Contact key rotation implemented and cross-reviewed (`Phase 8`, Person A).
- [ ] Independent third-party cryptographic and protocol security audit completed and remediated.
  - Until audited, keep the **"Experimental and Unaudited"** notice prominent in onboarding, README, and release notes.
- [ ] Zero known critical vulnerabilities at release.

## 2. Device, Battery & Accessibility Verification (Person B)
- [ ] Three-phone airplane-mode BLE relay (`A -> B -> C`) verified across Android API 26–30, API 31–33, and API 34–36.
- [ ] Battery drain per hour measured with `BatteryDutyCyclePolicy` active (including `< 20%` unplugged bridge pause).
- [ ] TalkBack / screen-reader accessibility verified on Offline banner, Red Internet Mode banner, Amber Public Radio banner, and Panic Wipe countdown (state never relies on color alone; WCAG contrast verified in light and dark modes).
- [ ] Verified `android:allowBackup="false"`, `dataExtractionRules`, and key-first Panic Wipe on physical devices.

## 3. Staged Distribution Track
1. **Stage 1 — CI Debug Builds:** Automatic APK artifacts from `.github/workflows/ci.yml`.
2. **Stage 2 — Signed GitHub APKs + SHA-256 Checksums:** Run `.github/workflows/release-apk.yml` with signing keystore secrets (`OMNIMESH_KEYSTORE_PATH`, `OMNIMESH_KEYSTORE_PASSWORD`, `OMNIMESH_KEY_ALIAS`, `OMNIMESH_KEY_PASSWORD`) and publish `SHA256SUMS.txt`.
3. **Stage 3 — F-Droid Submission:** Confirm 100% FOSS dependencies, reproducible release APK build, and no proprietary Play Services dependency.
4. **Stage 4 — Google Play Internal / Closed Testing & Staged Rollout:** Complete encryption export-compliance declaration and background connected-device foreground-service policy disclosure.
5. **Stage 5 — iOS TestFlight:** Follow once `app-ios/` passes Phase 3 golden-vector parity and Android ↔ iOS BLE exchange.
