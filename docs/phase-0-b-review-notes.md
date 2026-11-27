# Phase 0 — Person B Review Notes & Handoff (`AB0.1` / `AB0.2`)

> **Author:** Person B (Android and radio)  
> **Phase:** Phase 0 — Foundations and Specification  
> **Status:** `PREPARED — awaiting Person A drafts (A0.1, A0.2), physical BLE spike results (B0.1), and joint pairing (AB0.1 / AB0.2)`

This document records Person B's prepared contribution to joint tasks **`AB0.1`** (protocol spec & threat model pairing) and **`AB0.2`** (five-contract freeze & Phase 0 exit gate) without prematurely editing Person A's draft files (`docs/protocol-spec.md`, `docs/threat-model.md`, or A's core/storage contracts).

---

## 1. Person B Inputs for `docs/threat-model.md` (`AB0.1`)

When pairing on `docs/threat-model.md`, incorporate these Android, BLE, UI, and lifecycle trust boundaries:

### 1.1 BLE Radio & Metadata Surface
- **Advertising correlation:** Android BLE advertising exposes a device's RPA (Resolvable Private Address) plus OmniMesh service UUID / ephemeral peer token. Rotating the OmniMesh ephemeral ID every few minutes reduces passive tracking, **but** advertising the OmniMesh service UUID still signals OmniMesh presence to nearby scanners. Document this explicitly in the threat model.
- **Permission & location metadata (API 26–30):** On Android 8–11, BLE scanning requires `ACCESS_FINE_LOCATION` and system Location enabled. On Android 12+ (`API 31+`), `BLUETOOTH_SCAN` MUST declare `android:usesPermissionFlags="neverForLocation"` so the OS does not require location permission.
- **Unauthenticated BLE relays:** Because relays cannot verify encrypted sender identities, BLE must enforce bounded per-neighbor frame rate, connection slot caps, and maximum fragment sizes at the adapter/router boundary to prevent local battery/memory exhaustion DoS.

### 1.2 Android OS, Background & UI Surface
- **Backups disabled (`android:allowBackup="false"`):** Already enforced in `app-android/src/main/AndroidManifest.xml` (and verified by Robolectric test). Add `dataExtractionRules` / `fullBackupContent` exclusions as defense-in-depth for Android 12+ cloud/device-transfer backups.
- **Lockscreen & notification leakage:** The persistent connected-device foreground notification (`"Mesh running"` / `"Internet mode ON"`) MUST NEVER include message previews, sender names, or contact fingerprints. Notification visibility should be `VISIBILITY_PUBLIC` only for generic mode status, while message notifications (when added) must default to hiding sensitive content on lockscreen.
- **Screenshot / recents exposure:** Consider `FLAG_SECURE` option in hardening (or at least never leak keys/QR secret material; note contact QR contains public keys only).
- **Internet Mode visual & behavioral integrity:**
  - The red Material 3 alert theme + top banner text (`"INTERNET MODE ON: messages may travel over the internet"`) + `"BRIDGING for others"` suffix + persistent red notification with one-tap `"Turn off"` action + per-message internet icon MUST be backed by a single reactive `MessagingService.internetConsent` source of truth so UI and router can never disagree about whether internet is enabled.
  - Turning Internet Mode off MUST immediately close sockets/subscriptions and refuse all internet sends/receives/relays including queued fragments.
- **Panic wipe UX boundary:** Triple-tap on the app logo starts a cancellable 3-second `"Wiping... tap to cancel"` countdown. Only completion invokes `MessagingService.requestPanicWipe()`, which MUST delete the Android Keystore wrapping key **before** cleaning up database/cache files so an interrupted wipe still renders stored material unrecoverable.

---

## 2. Person B Inputs for `docs/protocol-spec.md` & `Transport` (`AB0.1`)

1. **BLE MTU & Frame Sizing:** Default ATT MTU is 23 bytes (20 bytes usable); negotiated MTU on modern Android phones is typically 247–517 bytes (`MTU - 3` usable), though some older API 26–30 chipsets cap around 185–247 bytes. Final conservative `maxPayloadBytes()` for BLE will be confirmed once `B0.1` runs on 2–3 real phones (`docs/ble-feasibility-spike.md`).
2. **BLE Screen-Off Scanning:** Android 8.1+ stops unfiltered BLE scans when the screen turns off. The BLE transport MUST advertise a fixed OmniMesh Service UUID so scanners can attach a hardware `ScanFilter` for screen-off discovery.
3. **Foreground Service Lifecycle:** Android 14+ (`API 34+`) requires `FOREGROUND_SERVICE_CONNECTED_DEVICE` and at least one granted runtime Bluetooth permission (`BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, or `BLUETOOTH_ADVERTISE`) before calling `startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)`. The `Transport` contract (`A0.1`) should expose clear non-fatal unavailability reasons (e.g., `PermissionMissing`, `RadioDisabled`) rather than throwing unhandled exceptions.
4. **Delivery State Clarity:** Ensure the wire/ack spec defines exact conditions for `Queued`, `WaitingInternetOff`, `Sent`, `SentUnconfirmed`, and `Delivered` so `MessagingService` and UI never misrepresent unconfirmed sends as delivered.

---

## 3. What Person B Needs from Person A

| Needed from Person A | Source Task | Why Person B Needs It |
| --- | --- | --- |
| Review & feedback on `MessagingService` draft (`docs/contracts/messaging-service.md` & `:core` interfaces) | `AB0.1` / `AB0.2` | Freeze `MessagingService` so B can start `B1.1` fake-service UI cleanly |
| Draft `docs/protocol-spec.md`, Protobuf schema, golden vectors, and `Transport` contract | `A0.1` | Needed for B's review and to define BLE adapter `B1.2` + shared conformance suite |
| Draft storage (`MessageStore`, `QueueStore`, `SeenCache`, `ContactStore`) and `KeyStore` contracts | `A0.2` | Needed for joint review of panic-wipe ordering and restart durability |
| Confirm Person A can build & run `./gradlew check assembleDebug` on their machine | `AB0.1` | Required by build plan before closing Phase 0 |

---

## 4. Phase 0 Exit Gate (`AB0.2`) Status Matrix

> **Phase 0 remains ACTIVE.** Do NOT advance to Phase 1 until every row below is `PASSED / APPROVED`.

| Gate Criterion | Owner | Current Status |
| --- | --- | --- |
| Wire format contract + Protobuf + golden vectors | A drafts (`A0.1`), Both approve | Pending (`A0.1` not started) |
| `Transport` contract + conformance suite spec | A drafts (`A0.1`), Both approve | Pending (`A0.1` not started) |
| `MessagingService` contract | B drafts (`B0.2`), Both approve | **Drafted by B** — awaiting A review & joint approval |
| Storage interfaces (`MessageStore`, `QueueStore`, `SeenCache`, `ContactStore`) | A drafts (`A0.2`), Both approve | Pending (`A0.2` not started) |
| `KeyStore` contract | A drafts (`A0.2`), Both approve | Pending (`A0.2` not started) |
| `docs/protocol-spec.md` & `docs/threat-model.md` paired and reviewed | Both (`AB0.1`) | B inputs prepared — awaiting A drafts & joint review |
| Physical BLE feasibility spike on 2–3 real phones (`B0.1`) | B (`B0.1`) | **Pending physical devices** (test plan & on-device probe ready) |
| Empty multi-module project builds and passes configured checks in CI | B sets up (`B0.2`), Both verify (`AB0.1`/`AB0.2`) | **Verified locally by B** — GitHub Actions CI run pending push/PR |
