# Phase 0 — BLE Feasibility Spike (`B0.1`)

> **Owner:** Person B (Android and radio)  
> **Phase:** Phase 0 — Foundations and Specification  
> **Status:** `BLOCKED / PENDING PHYSICAL PHONES` (no physical devices attached via `adb devices -l` on 2026-11-27; spike plan, device matrix, and on-device probe scaffold prepared for immediate execution once 2–3 phones are connected).

## 1. Purpose

Validate real-device Android Bluetooth Low Energy (BLE) feasibility before freezing the `Transport` contract (`AB0.2`) and starting the Phase 1 BLE adapter (`B1.2`). Findings feed directly into `AB0.1` (protocol spec and threat model bounds) and `B1.2` (frame sizing, GATT behavior, scanning/advertising duty cycles, and OEM background mitigations).

## 2. Target Device Fleet (Reserve for Phase 1 Acceptance)

Aim for **three physical Android phones across different vendors**, spanning the supported API range (`minSdk = 26`):

| Slot | Target Android Tier | Device Model | Manufacturer / OEM Skin | Android Version (API) | BLE Peripheral Adv Support? | Reserved for Phase 1? | Status |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Phone 1 | Older supported release (API 26–30, Android 8–11) | _TBD_ | _TBD_ | _TBD_ | _Pending_ | _Pending_ | Pending device |
| Phone 2 | Android 12 or 13 (API 31–33) | _TBD_ | _TBD_ | _TBD_ | _Pending_ | _Pending_ | Pending device |
| Phone 3 | Android 14+ (API 34–36) | _TBD_ | _TBD_ | _TBD_ | _Pending_ | _Pending_ | Pending device |

### Pre-flight Check Log

- **2026-11-27:** Checked `adb devices -l` with both `C:\Xiaomi\platformtools\adb.exe` and `D:\Android\Sdk\platform-tools\adb.exe`. Result: `List of devices attached` (0 devices). Physical BLE tests remain pending.

## 3. Spike Test Matrix & Measurements

Run the built-in **Phase 0 BLE Spike Probe** in `app-android` (`com.omnimesh.app.spike`) on 2–3 physical devices (with Airplane Mode ON + Bluetooth ON for offline checks) and record every field below.

### 3.1 Permissions by Android API Level

Verify runtime permission grant flows, denial recovery, and OS prompts on each tier:

| API Level | Required Permissions to Verify | Notes / Observed Quirks | Status |
| --- | --- | --- | --- |
| API 26–30 (Android 8–11) | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION`, Location services enabled toggle | Verify whether BLE scan returns empty results when system Location toggle is off | Pending |
| API 31–32 (Android 12–12L) | `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT` | Verify discovery works with `neverForLocation` flag and without `ACCESS_FINE_LOCATION` | Pending |
| API 33 (Android 13) | Above + `POST_NOTIFICATIONS` | Verify foreground service notification visibility when notification permission is granted vs denied | Pending |
| API 34–36 (Android 14–16) | Above + `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Verify `ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` start requirements and `SecurityException` guards when permissions are missing | Pending |

### 3.2 Advertising & Scanning Discovery

| Check | Target Measurement | Phone 1 ↔ Phone 2 | Phone 2 ↔ Phone 3 | Phone 1 ↔ Phone 3 |
| --- | --- | --- | --- | --- |
| Peripheral advertising (`BluetoothLeAdvertiser`) | Supported? `isMultipleAdvertisementSupported`, `isLeExtendedAdvertisingSupported`, max adv data bytes | Pending | Pending | Pending |
| Service UUID discovery latency | Time (ms) from start scan to first peer discovery (balanced vs low-latency mode) | Pending | Pending | Pending |
| Ephemeral ID rotation | Verify rotating a random 8-byte ephemeral ID in service data/advertising every ~3–5 minutes is picked up cleanly by peer scanners without stale connection leaks | Pending | Pending | Pending |
| Simultaneous advertise + scan | Verify each phone can advertise and scan concurrently without radio starvation | Pending | Pending | Pending |

### 3.3 Two-Way Raw-Frame Exchange (GATT)

Test raw opaque byte frames (no OmniMesh protocol envelope yet) using the spike GATT service (`0000F0A0-0000-1000-8000-00805F9B34FB`) and bidirectional characteristics:

| Check | Target Measurement | Result |
| --- | --- | --- |
| Negotiated ATT MTU | Observed `onMtuChanged` value (default 23 vs requested 517; usable payload = `MTU - 3`) across all phone pairs | Pending |
| Small raw frame (64 bytes) | Round-trip latency (ms) and success rate over 20 frames (Central → Peripheral write, Peripheral → Central notify/echo) | Pending |
| Fallback wire frame (232 bytes = 32 B header + 200 B payload) | Success rate & RTT over 20 frames; verifies whether fallback `CANONICAL_FRAG_PAYLOAD_BYTES = 200` works across all API tiers | Pending |
| Canonical v1 max wire frame (480 bytes = 32 B header + 448 B payload) | Success rate & RTT over 20 frames; confirms whether `CANONICAL_FRAG_PAYLOAD_BYTES = 448` fits single GATT write/notify (`MTU >= 483`) without link-layer sub-chunking | Pending |
| Max GATT attribute stress frame (512 bytes) | Whether single 512 B GATT write/notify succeeds reliably across all tested OEMs | Pending |
| Concurrent bi-directional traffic | Simultaneous A → B and B → A raw frame sends without GATT status 133 (`GATT_ERROR`) or dropped notifications | Pending |
| Connection stability & reconnect | Disconnect/reconnect recovery count and observed Android GATT error codes (`133`, `8`, `19`, `22`) | Pending |

### 3.4 Screen-Off, Background & OEM Battery Restrictions

| Check | Procedure | Phone 1 | Phone 2 | Phone 3 |
| --- | --- | --- | --- | --- |
| `connectedDevice` Foreground Service | Launch spike foreground service, background app, confirm persistent notification remains visible | Pending | Pending | Pending |
| Screen-off scan + advertise (10 min) | Lock screens on both phones for 10 min with `ScanFilter` set on the spike service UUID; verify discovery and frame exchange still trigger | Pending | Pending | Pending |
| Screen-off with no `ScanFilter` | Confirm Android 8.1+ blocks unfiltered BLE scans when screen is off (validating mandatory `ScanFilter` requirement) | Pending | Pending | Pending |
| Doze / Standby behavior (30 min) | Leave idle unplugged 30 min; measure whether service survives or is throttled/killed by OEM battery manager | Pending | Pending | Pending |
| OEM battery optimization notes | Record OEM-specific settings (e.g., Xiaomi/MIUI/HyperOS autostart & battery saver, Samsung Deep Sleeping Apps, OnePlus/ColorOS background kill, Pixel Adaptive Battery) | Pending | Pending | Pending |

## 4. How to Run the Spike on Physical Phones

1. Build and install the debug APK on 2–3 phones:
   ```bash
   ./gradlew :app-android:installDebug
   ```
   (Or run `./gradlew :app-android:assembleDebug` and install `app-android/build/outputs/apk/debug/app-android-debug.apk` via `adb -s <serial> install -r ...`.)
2. Open **OmniMesh** and tap **Open BLE Feasibility Spike (B0.1)**.
3. Grant the version-appropriate Bluetooth/location/notification permissions and note each OS prompt.
4. Start the **Connected-Device Spike Service**, enable **Advertise + GATT Server** on all test phones, and start **Scan**.
5. Select a discovered peer, request MTU (`517`), send `64 B`, `232 B`, `480 B`, and `512 B` test ping frames, and confirm bidirectional echo receipts in the live log.
6. Lock phone screens for 10+ minutes (with Airplane Mode ON + Bluetooth ON) and re-verify discovery and raw-frame exchange.
7. Fill in the tables in Sections 2–3 above and summarize recommended bounds in Section 5 below for `AB0.1` pairing.

## 5. Observed Limits & Recommendations for `AB0.1` / `Transport` Contract

> _Pending physical device measurements. Once Section 3 is filled in, record:_
> - Recommended conservative `maxPayloadBytes()` for BLE transport (expected safe floor around 180–244 bytes if GATT-only, or negotiated per-link / L2CAP CoC if reliable across all three phones).
> - Mandatory `ScanFilter` requirement for screen-off scanning on Android 8.1+.
> - Recommended advertising/scanning duty cycle and ephemeral ID rotation interval.
> - Minimum foreground service + OEM battery guidance needed in Phase 1 onboarding (`B1.3`).
