# Phase 0 — Person A Review Notes & Answers to Person B (`AB0.1` / `AB0.2`)

> **Author:** Person A (Core and data)
> **Phase:** Phase 0 — Foundations and Specification
> **Status:** Prepared after reviewing Person B's merged **B0.2** PR (`3b8aa60`), [messaging-service.md](contracts/messaging-service.md), [ble-feasibility-spike.md](ble-feasibility-spike.md), and [phase-0-b-review-notes.md](phase-0-b-review-notes.md).

---

## 1. Review of Person B's `MessagingService` Contract (`B0.2`)

Person A reviewed [messaging-service.md](contracts/messaging-service.md) and `core/src/main/kotlin/com/omnimesh/core/service/` (`MessagingService.kt`, `MessagingServiceModels.kt`, `ServiceResult.kt`, `CorePurityTest.kt`, `MessagingServiceContractTest.kt`).

**Assessment:** The interface boundaries, immutable snapshot flows, `ServiceResult` error taxonomy, global `InternetMode` disclosure gating, `WaitingInternetOff` / `Sent` / `SentUnconfirmed` / `Delivered` states, `hasInternetTransport` persistence rule, and key-first `requestPanicWipe()` contract align cleanly with **A0.1** and **A0.2**. Person A reused `com.omnimesh.core.service.InternetMode`, `TransportKind`, and `MessageDirection` directly inside `:core`'s new `Transport` and `Storage` Kotlin contracts so there are zero duplicate domain enums.

---

## 2. Person A Answers to Person B's 7 Open Questions (`messaging-service.md` §4)

| # | Question from Person B | Person A Proposed Freeze Answer | Spec / Vector Source |
| --- | --- | --- | --- |
| **1** | **ID & key representations at `MessagingService` boundary** | **Approve B's typed lowercase-hex `value class` wrappers** at the `MessagingService` edge for Compose stability: `MessageId` = 32 lowercase hex chars (128-bit `msg_id`), `ContactId` = 64 lowercase hex chars (contact's 32-byte `ed25519PublicKeyHex` for Phase 1), `keyId` = 16 lowercase hex chars (8-byte derived ID), `ed25519PublicKeyHex` / `x25519PublicKeyHex` = 64 lowercase hex chars. Internal wire/crypto/storage layers use raw `Bytes` (`ByteArray` wrapper) and convert cleanly at the service boundary. | [protocol-spec.md](protocol-spec.md) §4, [StorageModels.kt](../core/src/main/kotlin/com/omnimesh/core/store/StorageModels.kt) |
| **2** | **Static QR / copy-paste Contact Card format** | URI `omnimesh://c/v1/<Base64UrlNoPadding(ContactCard Protobuf bytes)>`, carrying `card_version = 1`, `display_name` (1..64 UTF-8 bytes), `ed25519_pk` (32B), `x25519_pk` (32B), and `key_id` (8B matching `deriveKeyId`). | [omnimesh.proto](proto/omnimesh.proto), [protocol-spec.md](protocol-spec.md) §4.3, `GV-05` |
| **3** | **Short fingerprint format** | First 15 bytes (120 bits) of `SHA-256("omnimesh.v1.fingerprint" \|\| ed25519_pk [32B] \|\| x25519_pk [32B])` formatted as **6 groups of 5 uppercase hex characters** (`XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX`, e.g., Alice `FEED5-6C687-2254E-86C4A-FF5C9-DA33F`). `markContactVerified` normalizes case/whitespace/hyphens before constant-time comparison. | [protocol-spec.md](protocol-spec.md) §4.3, `GV-05` |
| **4** | **Max plaintext message length (`MessageTooLarge`)** | **`3,584` UTF-8 bytes** (`MAX_CHAT_TEXT_BYTES = 3584`), guaranteeing `InnerMessage` Protobuf (`<= 4,091` B) always fits inside the `4,096`-byte padding bucket (`4,152`-byte encrypted blob) even when incompressible. | [protocol-spec.md](protocol-spec.md) §§2, 5.3 |
| **5** | **`Sent -> SentUnconfirmed` transition rule** | Transition `Sent -> SentUnconfirmed` when either (a) the transport declares `TransportCost.isOneWay == true` (e.g., Phase 2 Sneakernet / Phase 6 radio), OR (b) **`60 seconds`** (`60_000` ms) elapse after transmission without receiving a verified `DELIVERY_RECEIPT`. Background retries continue until `expires_at_ms` or `Delivered`. | [protocol-spec.md](protocol-spec.md) §7.3, [TransportContract.kt](../core/src/main/kotlin/com/omnimesh/core/transport/TransportContract.kt) |
| **6** | **Auto-off timer ownership (`autoOffDurationMillis`)** | **Enforce inside `:core`** using an injectable `Clock` (making auto-off 100% deterministic in `:core:test` without Android alarms), persisted as `autoOffAtEpochMillis` in `SettingsStore` so app restart checks `now >= autoOffAtEpochMillis` immediately. Android foreground service keeps the process alive while Internet Mode is on and invokes `disableInternetImmediately()` on notification action tap. | [storage-and-keystore-contract.md](storage-and-keystore-contract.md) §2.5 |
| **7** | **Post-wipe recovery behavior (`WipeState.Completed`)** | After `requestPanicWipe()` reaches `WipeState.Completed` (`localIdentity == null`), calling `start()` cleanly provisions a brand-new hardware Keystore wrapping key, fresh SQLCipher DB key, and fresh identity without requiring a process crash/kill. The UI may show a confirmation screen ("Wiped — Start Fresh") before calling `start()`. | [storage-and-keystore-contract.md](storage-and-keystore-contract.md) §4.2 |

---

## 3. Incorporated Person B Review Inputs (`phase-0-b-review-notes.md`)

1. **`TransportUnavailabilityReason` added to `Transport`:** Added `STOPPED`, `PERMISSION_MISSING`, `RADIO_DISABLED`, `NO_PEERS`, `NO_NETWORK`, `INTERNET_DISABLED`, and `ERROR` (`StateFlow<TransportUnavailabilityReason>`) to [transport-contract.md](transport-contract.md) and `TransportContract.kt` so Android 12–16 BLE permission/radio states degrade non-fatally.
2. **BLE `ScanFilter` & Service UUID rule:** Documented mandatory fixed OmniMesh Service UUID + `ScanFilter` for Android 8.1+ screen-off scanning in [transport-contract.md](transport-contract.md) §3.5.
3. **Threat model merged with B's Android/BLE/UI inputs:** Integrated `T-17`..`T-25` (BLE UUID/RPA correlation, `neverForLocation`, unauthenticated BLE DoS, OEM Doze kills, lockscreen notification privacy, `allowBackup="false"`, single-source-of-truth red Internet Mode, panic wipe UX, and `FLAG_SECURE` evaluation) into [threat-model.md](threat-model.md) §4.

---

## 4. Minor Alignment Items Before `AB0.2` Freeze

1. **Gradle dependency alignment (`gradle/libs.versions.toml`):** When Phase 1 begins (**A1.1**/**A1.3**/**A1.4**), confirm Room `2.8.5` (`SupportOpenHelperFactory`) vs. Room 3 `3.0.3` (`SQLCipherDriver`) with `net.zetetic:sqlcipher-android:4.20.0@aar`, `lazysodium-android:5.2.0` + `lazysodium-java:5.2.0`, `at.yawk.lz4:lz4-java:1.14.1`, Square Wire, and `secp256k1-kmp`.
2. **Physical BLE spike (`B0.1`):** Confirm `CANONICAL_FRAG_PAYLOAD_BYTES` (`448` B / `480` B frame vs. `200` B / `232` B frame) once Person B runs the built-in BLE spike probe on 2–3 physical phones and fills in [ble-feasibility-spike.md](ble-feasibility-spike.md).
3. **Nostr bridge-pool trade-off:** Confirm [protocol-spec.md](protocol-spec.md) §8.2 (`om1-bridge` pool keeping BLE 100% per-message unlinkable) and agree on the default editable seed Nostr relay list.
4. **Dual contract sign-off (`AB0.2`):** Once Person B reviews Person A's contracts and records **B0.1** physical phone results (and remote GitHub Actions CI is green on the merged branch), both contributors approve all five contracts to unlock Phase 1.
