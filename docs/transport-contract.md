# OmniMesh Transport Interface & Conformance Contract (Phase 0 Draft — v0.1)

> **Status:** Draft by Person A (**A0.1**), updated during **AB0.1** with Person B's review notes ([phase-0-b-review-notes.md](phase-0-b-review-notes.md)) — pending **B0.1** real-phone MTU check and dual approval (**AB0.2**).
> **Kotlin Source of Truth (pure Kotlin, zero Android imports):** [`core/src/main/kotlin/com/omnimesh/core/transport/TransportContract.kt`](../core/src/main/kotlin/com/omnimesh/core/transport/TransportContract.kt)
> **Scope:** Covers the `Transport` contract (one of the five frozen contracts required at the Phase 0 gate) and the shared Transport Conformance Test Suite exercised by **Fake** (`simulator/`), **BLE** (`transports/ble-mesh/`), and **Nostr** (`transports/internet-nostr/`).

---

## 1. Design Principles

1. **Opaque byte pipes:** A `Transport` sends and receives complete OmniMesh wire frames (`ByteArray`) without parsing headers, decrypting payloads, checking signatures, or making routing decisions.
2. **Router owns policy:** Transport eligibility (including global Internet Mode opt-in, bridge policy, TTL, deduplication, and retries) lives exclusively in `core/routing`.
3. **No Android APIs in `core/`:** All types in this contract reside in pure Kotlin (`com.omnimesh.core.transport`) using `kotlinx.coroutines` and `StateFlow`/`SharedFlow`.
4. **Strict shutdown guarantees:** Calling `stop()` immediately halts inbound emissions and outbound transmissions, releasing sockets, GATT callbacks, or scan/advertise handles.

---

## 2. Kotlin Interface Contract (`core/transport`)

```kotlin
package com.omnimesh.core.transport

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Stable identifier for each transport adapter implementation.
 */
enum class TransportId(val wireName: String) {
    FAKE("fake"),
    BLE("ble"),
    INTERNET_NOSTR("internet-nostr"),
    // Phase 2+: SNEAKERNET, QR_OPTICAL, NFC, WIFI, AUDIO_ULTRASONIC, LORA, RADIO_AUDIO
}

/**
 * High-level policy category used by core/routing to enforce global opt-in rules.
 */
enum class TransportCategory {
    LOCAL_RADIO,   // BLE, Wi-Fi (allowed in offline mode)
    INTERNET,      // Nostr (FORBIDDEN unless global Internet Mode is ON or BRIDGE)
    ZERO_RADIO,    // Phase 2+: Sneakernet, QR, NFC
    VIRTUAL,       // Simulator fake transport
}

/**
 * Explicit adapter lifecycle state.
 */
enum class TransportState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR,
}

/**
 * Opaque, transport-scoped neighbor handle (e.g., rotating BLE session token,
 * virtual node ID, or relay identifier). Never persisted across app restarts.
 */
@JvmInline
value class PeerId(val value: String)

enum class LatencyClass { FAST, MEDIUM, SLOW, DELAYED }
enum class ImpactLevel { LOW, MEDIUM, HIGH }
enum class PrivacyExposure { LOCAL_PROXIMITY, INTERNET_METADATA }

/**
 * Non-fatal reason explaining why `isAvailable` is currently false.
 * Incorporates Person B's AB0.1 review note for Android 12–16 BLE permission and radio states.
 */
enum class TransportUnavailabilityReason {
    NONE,
    STOPPED,
    PERMISSION_MISSING,
    RADIO_DISABLED,
    NO_PEERS,
    NO_NETWORK,
    INTERNET_DISABLED,
    ERROR,
}

data class TransportCost(
    val latencyClass: LatencyClass,
    val batteryImpact: ImpactLevel,
    val privacyExposure: PrivacyExposure,
    val metered: Boolean,
    val isOneWay: Boolean = false,
)

/**
 * Single opaque wire frame received from a transport adapter.
 */
class InboundFrame(
    val transportId: TransportId,
    val bytes: ByteArray,
    val fromPeer: PeerId?,
    val receivedAtMonotonicMs: Long,
    val receivedAtWallMs: Long,
)

/**
 * Outcome of attempting to transmit a single opaque wire frame.
 */
sealed interface SendResult {
    /** Frame was handed off / written to the link or accepted by at least one relay. */
    data object Sent : SendResult

    /** Recoverable error (e.g., busy link, peer disconnected mid-write, relay timeout). */
    data class TransientFailure(
        val reason: String,
        val retryAfterMs: Long? = null,
    ) : SendResult

    /** Non-recoverable frame error (e.g., empty frame or size > maxPayloadBytes()). */
    data class PermanentFailure(val reason: String) : SendResult

    /** Transport is STOPPED, STOPPING, or currently unavailable (no link/permissions). */
    data object Unavailable : SendResult
}

/**
 * Common adapter contract implemented by Fake, BLE, Nostr, and all future transports.
 */
interface Transport {
    val id: TransportId
    val category: TransportCategory

    /** Current lifecycle state. Initial value MUST be TransportState.STOPPED. */
    val state: StateFlow<TransportState>

    /**
     * True iff state == RUNNING and the underlying medium is usable right now
     * (e.g., Bluetooth enabled + permissions granted, or >= 1 Nostr relay connected).
     */
    val isAvailable: StateFlow<Boolean>

    /**
     * Non-fatal explanation whenever `isAvailable == false` (e.g., PERMISSION_MISSING,
     * RADIO_DISABLED, INTERNET_DISABLED) so adapters degrade safely without crashing callers.
     */
    val unavailabilityReason: StateFlow<TransportUnavailabilityReason>

    /**
     * Currently reachable transport-scoped peers.
     * - BLE / Fake: active reachable neighbor peer IDs.
     * - Nostr: active connected relay peer IDs (or empty when disconnected).
     */
    val connectedPeers: StateFlow<Set<PeerId>>

    /**
     * Hot stream of received opaque wire frames.
     * Adapters MUST NOT drop frames silently while RUNNING under normal load
     * (recommended extraBufferCapacity >= 64, BufferOverflow.SUSPEND or bounded drop with metric).
     */
    val inboundFrames: SharedFlow<InboundFrame>

    /**
     * Maximum single wire frame size in bytes accepted by send().
     * Phase 1 adapters MUST support at least 480 bytes (matching protocol-spec.md v1 max frame),
     * unless adjusted jointly at AB0.1 following the B0.1 BLE spike.
     */
    fun maxPayloadBytes(): Int

    /** Static or dynamically updated cost descriptor for router policy. */
    fun estimatedCost(): TransportCost

    /**
     * Start the transport. Idempotent when already STARTING or RUNNING.
     * On failure (e.g., missing BLE permissions), transitions to ERROR (or STOPPED)
     * with isAvailable = false without crashing the caller.
     */
    suspend fun start()

    /**
     * Stop the transport immediately and release all resources (sockets, subscriptions,
     * BLE scans/advertisements/GATT handles). Idempotent when already STOPPED.
     * MUST complete promptly (target <= 250 ms for internet shutdown).
     */
    suspend fun stop()

    /**
     * Send one opaque wire frame.
     * - If peer != null: send to that specific neighbor/relay if reachable.
     * - If peer == null: send/broadcast to all currently eligible connected peers/relays
     *   (returning Sent if at least one peer/relay accepted the frame).
     * Adapters MUST defensively copy or treat `frame` as immutable.
     */
    suspend fun send(frame: ByteArray, peer: PeerId? = null): SendResult
}
```

### 2.1 Optional Nostr Mode Control Extension (`InternetTransportController`)
Because `core/routing` controls global Internet Mode (`OFF`, `OWN_MESSAGES`, `BRIDGE`), the Nostr adapter additionally exposes a narrow configuration interface in `core/transport`:

```kotlin
enum class InternetMode {
    OFF,
    OWN_MESSAGES,
    BRIDGE,
}

data class NostrSubscriptionConfig(
    val mode: InternetMode,
    val relayUrls: List<String>,
    val ownMailboxTags: Set<String>, // 3-day rotating tags: day-1, day, day+1
)

interface NostrTransportControl : Transport {
    /**
     * Update mode, editable relay list, or rotating daily mailbox tags.
     * If config.mode == InternetMode.OFF, MUST immediately behave as stop()
     * (close all sockets & subscriptions, perform zero network I/O).
     */
    suspend fun configure(config: NostrSubscriptionConfig)

    /**
     * Send an own-message frame tagged with the recipient's daily Nostr mailbox tag.
     * Used ONLY for locally originated messages/receipts when mode != OFF.
     * When mode == OFF, MUST return SendResult.Unavailable with zero network I/O.
     */
    suspend fun sendAddressed(frame: ByteArray, recipientMailboxTag: String, relayExpirySec: Long): SendResult

    /**
     * Send a third-party relayed frame tagged with "om1-bridge".
     * Allowed ONLY when mode == BRIDGE; otherwise MUST return SendResult.Unavailable.
     */
    suspend fun sendBridged(frame: ByteArray, relayExpirySec: Long): SendResult
}
```

---

## 3. Lifecycle and Threading Guarantees

1. **Lifecycle state transitions:**
   - `STOPPED -> STARTING -> RUNNING -> STOPPING -> STOPPED`
   - Any start/runtime failure transitions to `ERROR` with `isAvailable == false`; calling `stop()` resets `ERROR -> STOPPED`, and calling `start()` may retry `ERROR -> STARTING`.
2. **Thread safety & coroutine cancellation:**
   - `start()`, `stop()`, and `send()` MUST be safe to invoke concurrently from any coroutine dispatcher.
   - `send()` MUST respect coroutine cancellation and never block the main thread.
3. **Frame immutability:**
   - Callers MUST NOT mutate `frame` after calling `send()`, and adapters MUST NOT mutate `frame` in place.
   - Each `InboundFrame.bytes` MUST be an isolated `ByteArray` owned by the receiver.
4. **Zero I/O when stopped:**
   - While `state` is `STOPPED` or `STOPPING`, no radio advertisement, BLE scan, GATT write, DNS query, or WebSocket frame may be initiated.
5. **BLE-specific contract notes (aligned with Person B `B0.1` / `AB0.1` notes):**
   - **Mandatory `ScanFilter`:** Android 8.1+ stops unfiltered BLE scans when the screen turns off. The BLE adapter MUST advertise a fixed OmniMesh Service UUID so peer scanners attach a hardware `ScanFilter`.
   - **Non-fatal permission/radio handling:** On Android 14+ (`API 34+`), missing `BLUETOOTH_SCAN`/`CONNECT`/`ADVERTISE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, or Bluetooth radio off MUST transition `isAvailable = false` with `unavailabilityReason = PERMISSION_MISSING` or `RADIO_DISABLED` rather than throwing unhandled `SecurityException`s.
   - **MTU & framing:** If a connected BLE peer negotiates an ATT MTU smaller than `maxPayloadBytes() + 3`, the BLE adapter either handles link-layer frame segmentation internally before emitting complete OmniMesh wire frames on `inboundFrames`, OR **AB0.1** adjusts `CANONICAL_FRAG_PAYLOAD_BYTES` (e.g., `200` B / `232` B frame) once **B0.1** physical device results are recorded.
   - **Ephemeral peer tokens:** BLE peer IDs MUST use rotating ephemeral session tokens (never expose stable device identity in BLE advertisements).

---

## 4. Shared Transport Conformance Test Contract

Every Phase 1 transport adapter (**Fake**, **BLE**, and **Nostr**) MUST pass this identical conformance suite via a shared harness interface (`TransportPairHarness` providing connected Node A and Node B instances, plus a local mock relay for Nostr and a raw-frame test harness for BLE):

| Test ID | Name | Assertion | Applies To |
| --- | --- | --- | --- |
| `TC-01` | Initial stopped state | Freshly constructed adapter has `state == STOPPED`, `isAvailable == false`, `connectedPeers.isEmpty()`. | All |
| `TC-02` | Send while stopped | Calling `send(validFrame)` while `STOPPED` returns `SendResult.Unavailable` and performs **0** transmissions. | All |
| `TC-03` | Idempotent start | Calling `start()` twice while running remains `RUNNING`, does not throw, and does not duplicate received frames. | All |
| `TC-04` | Idempotent stop | Calling `stop()` while already `STOPPED`, or twice in a row, succeeds without throwing. | All |
| `TC-05` | Binary frame fidelity | Sending arbitrary binary frames (containing `0x00`, `0xFF`, random bytes, lengths `1`, `32`, `376`, `maxPayloadBytes()`) delivers byte-for-byte identical `InboundFrame.bytes` to peer B. | All |
| `TC-06` | Bounds rejection | `send(ByteArray(0))` and `send(ByteArray(maxPayloadBytes() + 1))` return `SendResult.PermanentFailure` without transmitting or crashing. | All |
| `TC-07` | Opacity | Sending a frame whose bytes are NOT valid OmniMesh headers still transfers verbatim — proves the adapter does not parse or mutate protocol bytes. | All |
| `TC-08` | Immediate stop cutoff | After `stop()` returns, `state == STOPPED`, `isAvailable == false`, subsequent `send()` returns `Unavailable`, and frames sent by peer B are NOT emitted on A's `inboundFrames`. | All |
| `TC-09` | Restart cycle | `start() -> send/receive -> stop() -> start() -> send/receive` succeeds cleanly with zero leaked connections or duplicate emissions. | All |
| `TC-10` | Burst handling | Sending `20` rapid sequential/concurrent frames (`<= maxPayloadBytes()`) returns deterministic `SendResult` for every call without deadlocking; valid frames arrive intact (or report explicit `TransientFailure`). | All |
| `TC-11` | Internet zero-I/O & mode isolation | In `InternetMode.OFF`: `0` active sockets/subscriptions, `send()`/`sendAddressed()`/`sendBridged()` return `Unavailable` with `0` relay requests. In `OWN_MESSAGES`: `sendBridged()` returns `Unavailable`. Transitioning `BRIDGE/OWN_MESSAGES -> OFF` closes all mock-relay sockets within `250 ms`. | Nostr (`category == INTERNET`) |

---

## 5. Open Items for AB0.1 Joint Review with Person B

1. Confirm `maxPayloadBytes() >= 480` against **B0.1** real-phone BLE ATT MTU findings.
2. Confirm how `BLE` reports `isAvailable` when Bluetooth is toggled off or Android 12+ (`BLUETOOTH_SCAN`/`CONNECT`/`ADVERTISE`) permissions are revoked mid-run.
3. Confirm `TransportPairHarness` structure so **B1.2** (BLE raw-frame harness) and **A1.2/A1.4** (Fake & Nostr conformance) run inside the same JUnit/Gradle test suite.
