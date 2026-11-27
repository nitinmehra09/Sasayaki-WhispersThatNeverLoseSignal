# Code Standards

## General

- Keep protocol rules in the portable core and Android UI and device integration at the app or adapter boundary.
- Keep transport adapters focused on sending and receiving raw frames. Apply routing and transport eligibility in the core so policy is consistent across adapters.
- Preserve compatibility with the agreed envelope version and fields when changing serialization. Record wire-format decisions in the protocol spec before relying on them in an adapter.
- Use reviewed crypto implementations. Keep crypto independent of transports, maintain golden vectors, and jointly review changes to cryptographic composition or key handling.

## Kotlin and Android

- Use pure Kotlin for the portable core and Kotlin, coroutines/Flow, and Compose Material 3 for the Android app. Use Android BLE APIs and isolate Android-specific dependencies from the core.
- Set `minSdk = 26` and target the latest stable SDK at setup (pinned to `compileSdk = 36` / `targetSdk = 36`, Android 16 stable, with Gradle 9.4.1, AGP 9.2.1, Kotlin 2.2.10, and JDK 21). Use Gradle Kotlin DSL and version catalogs (`gradle/libs.versions.toml`), ktlint (`org.jlleitschuh.gradle.ktlint`), detekt (`dev.detekt`), and GitHub Actions (`.github/workflows/ci.yml`).

### Build and Verification Commands

Run from the repository root with JDK 21:

- Format Kotlin and build scripts: `./gradlew ktlintFormat` (Windows: `.\gradlew.bat ktlintFormat`)
- Check style (ktlint): `./gradlew ktlintCheck --no-daemon`
- Run static analysis (detekt): `./gradlew detekt --no-daemon`
- Run all JVM unit, Kotest property, and Robolectric unit tests: `./gradlew :core:test :simulator:test :transports:internet-nostr:test :transports:ble-mesh:testDebugUnitTest :app-android:testDebugUnitTest --no-daemon`
  - *Windows note:* If your Windows username contains spaces, Robolectric 4.16's native runtime URL-encodes spaces under `~/.m2`; pass `-Duser.home=<8.3-short-path>` when running Android unit tests.
- Assemble Android debug APK: `./gradlew :app-android:assembleDebug --no-daemon`

## Data and Storage

- Back the queue with Room and SQLCipher through the core interfaces. Persist before send, make retries idempotent, and preserve queued messages across app restarts and internet shutdown.
- Wrap app keys and the random database key through Android Keystore. Delete wrapping keys before cleaning up files during panic wipe.
- Keep contacts' verified state tied to fingerprint verification. Keep delivered state tied to acknowledgement.
- Apply the approved per-neighbor and per-transport bounds. Record exact wire validation, queue limits, and expiry behavior in the protocol spec.

## File Organization

| Area | Responsibility |
| --- | --- |
| `core/` | Protocol, crypto rules, routing, and storage logic without mobile platform APIs |
| `transports/` | Adapters, starting with BLE and internet |
| `app-android/` | Compose UI and Android-specific app integration |
| `simulator/` | Virtual links, nodes, and routing scenarios |
| `docs/` | Protocol specification and threat model |
| `context/` | Project constraints, working decisions, and progress |

## Verification

- Use JUnit and Kotest property checks for envelopes, cryptography, fragmentation, expiry, and dedupe. Include drops, reordering, duplicates, and conflicting fragments. Use Robolectric where it fits Android behavior.
- Use the simulator for multiple nodes, variable link loss and latency, and forwarding behavior before relying on physical BLE testing.
- Exercise the documented Phase 1 cases on phones, including two-device offline exchange, a three-device relay, queue recovery after restart, and dedupe across BLE and internet.
- Use one transport conformance suite for the fake, BLE, and Nostr adapters. Test internet consent and immediate shutdown, including continued local queue processing.
- Cover replay, tampering, sender spoofing, and spam. Require passing CI and cross-review of security-critical changes before merge.

These conventions draw on §§5–8, 10–12, and 18 of the [project brief](../docs/OmniMesh-Project-Doc.md).
