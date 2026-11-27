# OmniMesh iOS Starter (Phase 3 Pre-Gate Scaffold — Person B)

Native Swift + SwiftUI starter package for the Phase 3 iOS track (`OmniMesh-Project-Doc.md` §8.2 & Phase 3).

## What Is Included
- `Package.swift` — SwiftPM package (`OmniMeshIOSCore`) targeting iOS 16+ / macOS 13+.
- `OmniMeshModels.swift` — Mirrors the frozen Phase 0/1 `InternetConsentState`, `InternetMode`, `VerificationStatus`, and `GV-05` 6×5 uppercase hex fingerprint normalization rules.
- `OmniMeshRootView.swift` — SwiftUI shell implementing offline-by-default normal theme vs. red Internet Mode alert banner and first-use disclosure.
- `OmniMeshIOSCoreTests.swift` — XCTest unit tests runnable on macOS via `swift test`.

## Next Steps When Phase 3 Opens
1. Complete the Phase 3 core-sharing evaluation (Kotlin Multiplatform XCFramework vs. native Swift verified against `docs/vectors/phase0-golden-vectors.json`).
2. Add CoreBluetooth BLE central/peripheral manager + MultipeerConnectivity Wi-Fi upgrade + Core NFC contact reader.
3. Document iOS background BLE limits honestly in onboarding (iOS suspends aggressive background scanning/relaying compared to Android `connectedDevice` foreground services).
