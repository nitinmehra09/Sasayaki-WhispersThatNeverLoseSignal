package com.omnimesh.transport.ble

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

public enum class BleEngineState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR,
}

public enum class BleUnavailabilityReason {
    NONE,
    STOPPED,
    PERMISSION_MISSING,
    RADIO_DISABLED,
    NO_PEERS,
    ERROR,
}

public data class BleRawInboundFrame(
    val bytes: ByteArray,
    val fromPeerToken: String,
    val receivedAtMonotonicMs: Long,
    val receivedAtWallMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BleRawInboundFrame) return false
        return bytes.contentEquals(other.bytes) &&
            fromPeerToken == other.fromPeerToken &&
            receivedAtMonotonicMs == other.receivedAtMonotonicMs &&
            receivedAtWallMs == other.receivedAtWallMs
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + fromPeerToken.hashCode()
        result = 31 * result + receivedAtMonotonicMs.hashCode()
        result = 31 * result + receivedAtWallMs.hashCode()
        return result
    }
}

public sealed interface BleSendOutcome {
    public data object Sent : BleSendOutcome

    public data class TransientFailure(
        val reason: String,
    ) : BleSendOutcome

    public data class PermanentFailure(
        val reason: String,
    ) : BleSendOutcome

    public data object Unavailable : BleSendOutcome
}

public sealed interface BleRadioStartResult {
    public data object Started : BleRadioStartResult

    public data object PermissionMissing : BleRadioStartResult

    public data object RadioDisabled : BleRadioStartResult

    public data class Failed(
        val reason: String,
    ) : BleRadioStartResult
}

/**
 * Low-level BLE radio bridge abstraction implemented by Android BLE GATT/Scan/Advertise
 * on real phones and by an in-memory link simulator in unit/conformance tests (`B1.2`).
 */
public interface BleRadioBridge {
    public fun startRadio(
        ephemeralAdvertisingId: ByteArray,
        listener: BleRadioEventListener,
    ): BleRadioStartResult

    public fun stopRadio()

    public fun refreshDiscoveryIfIdle() {}

    public suspend fun writeChunk(
        peerToken: String,
        chunkBytes: ByteArray,
    ): Boolean
}

public interface BleRadioEventListener {
    public fun onPeerConnected(
        peerToken: String,
        negotiatedMtu: Int,
    )

    public fun onPeerMtuUpdated(
        peerToken: String,
        negotiatedMtu: Int,
    )

    public fun onPeerDisconnected(peerToken: String)

    public fun onChunkReceived(
        peerToken: String,
        chunkBytes: ByteArray,
    )

    public fun onRadioStateChanged(
        radioEnabled: Boolean,
        permissionsGranted: Boolean,
    )
}

internal interface BleEngineObserver {
    fun onStateSynced()

    fun onFrameReceived(frame: BleRawInboundFrame)
}

/**
 * Raw-frame BLE mesh transport engine (`B1.2`).
 *
 * Satisfies all opaque raw-frame lifecycle, fidelity, bounds, shutdown, burst, and non-fatal
 * permission/radio requirements (`TC-01`..`TC-10` in `docs/transport-contract.md`) and wraps
 * cleanly behind `com.omnimesh.core.transport.Transport`.
 */
public class BleRawFrameEngine(
    private val radioBridge: BleRadioBridge,
    public val maxPayloadBytes: Int = BleMeshTransportModule.DEFAULT_MAX_PAYLOAD_BYTES,
    private val peerRegistry: BleEphemeralPeerRegistry = BleEphemeralPeerRegistry(),
    private val reassembler: BleLinkReassembler = BleLinkReassembler(maxWireFrameBytes = maxPayloadBytes),
    private val monotonicClockMs: () -> Long = System::nanoTime.let { nano -> { nano() / 1_000_000L } },
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    private val lifecycleMutex = Mutex()
    private val peerSendMutexes = ConcurrentHashMap<String, Mutex>()
    private val linkFrameCounter = AtomicInteger(1)

    @Volatile
    internal var observer: BleEngineObserver? = null

    @Volatile
    private var radioEnabledFlag: Boolean = true

    @Volatile
    private var permissionsGrantedFlag: Boolean = true

    private val _state = MutableStateFlow(BleEngineState.STOPPED)
    public val state: StateFlow<BleEngineState> = _state.asStateFlow()

    private val _isAvailable = MutableStateFlow(false)
    public val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _unavailabilityReason = MutableStateFlow(BleUnavailabilityReason.STOPPED)
    public val unavailabilityReason: StateFlow<BleUnavailabilityReason> = _unavailabilityReason.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<String>>(emptySet())
    public val connectedPeers: StateFlow<Set<String>> = _connectedPeers.asStateFlow()

    private val _inboundFrames = MutableSharedFlow<BleRawInboundFrame>(extraBufferCapacity = 64)
    public val inboundFrames: SharedFlow<BleRawInboundFrame> = _inboundFrames.asSharedFlow()

    private val radioListener =
        object : BleRadioEventListener {
            override fun onPeerConnected(
                peerToken: String,
                negotiatedMtu: Int,
            ) {
                val active = _state.value == BleEngineState.STARTING || _state.value == BleEngineState.RUNNING
                if (active && peerRegistry.registerPeer(peerToken, negotiatedMtu)) {
                    syncAvailability()
                }
            }

            override fun onPeerMtuUpdated(
                peerToken: String,
                negotiatedMtu: Int,
            ) {
                if (_state.value == BleEngineState.STARTING || _state.value == BleEngineState.RUNNING) {
                    peerRegistry.updatePeerMtu(peerToken, negotiatedMtu)
                }
            }

            override fun onPeerDisconnected(peerToken: String) {
                peerRegistry.removePeer(peerToken)
                reassembler.clearPeer(peerToken)
                syncAvailability()
            }

            override fun onChunkReceived(
                peerToken: String,
                chunkBytes: ByteArray,
            ) {
                if (_state.value != BleEngineState.RUNNING) return
                val nowMono = monotonicClockMs()
                val reassembled = reassembler.acceptChunk(peerToken, chunkBytes, nowMono)
                val validFrame =
                    reassembled != null &&
                        reassembled.isNotEmpty() &&
                        reassembled.size <= maxPayloadBytes &&
                        peerRegistry.allowInboundFrame(peerToken, nowMono)
                if (validFrame) {
                    val frameBytes = requireNotNull(reassembled).copyOf()
                    val inbound =
                        BleRawInboundFrame(
                            bytes = frameBytes,
                            fromPeerToken = peerToken,
                            receivedAtMonotonicMs = nowMono,
                            receivedAtWallMs = wallClockMs(),
                        )
                    _inboundFrames.tryEmit(inbound)
                    observer?.onFrameReceived(inbound)
                }
            }

            override fun onRadioStateChanged(
                radioEnabled: Boolean,
                permissionsGranted: Boolean,
            ) {
                radioEnabledFlag = radioEnabled
                permissionsGrantedFlag = permissionsGranted
                syncAvailability()
            }
        }

    public suspend fun start() {
        lifecycleMutex.withLock {
            if (_state.value == BleEngineState.RUNNING || _state.value == BleEngineState.STARTING) {
                return
            }
            _state.value = BleEngineState.STARTING
            attemptStartRadioLocked()
        }
    }

    /**
     * Re-attempts starting the underlying BLE radio when the engine is already running but was
     * previously degraded due to missing runtime permissions or disabled Bluetooth.
     */
    public suspend fun refreshRadioIfNeeded() {
        lifecycleMutex.withLock {
            val degraded = !permissionsGrantedFlag || !radioEnabledFlag
            if (_state.value == BleEngineState.RUNNING && degraded) {
                attemptStartRadioLocked()
            } else if (_state.value == BleEngineState.RUNNING && _connectedPeers.value.isEmpty()) {
                radioBridge.refreshDiscoveryIfIdle()
            }
        }
    }

    private fun attemptStartRadioLocked() {
        val advId = peerRegistry.currentAdvertisingId(monotonicClockMs())
        when (radioBridge.startRadio(advId, radioListener)) {
            BleRadioStartResult.Started -> {
                radioEnabledFlag = true
                permissionsGrantedFlag = true
                _state.value = BleEngineState.RUNNING
            }
            BleRadioStartResult.PermissionMissing -> {
                permissionsGrantedFlag = false
                _state.value = BleEngineState.RUNNING
            }
            BleRadioStartResult.RadioDisabled -> {
                permissionsGrantedFlag = true
                radioEnabledFlag = false
                _state.value = BleEngineState.RUNNING
            }
            is BleRadioStartResult.Failed -> {
                _state.value = BleEngineState.ERROR
            }
        }
        syncAvailability()
    }

    public suspend fun stop() {
        lifecycleMutex.withLock {
            if (_state.value == BleEngineState.STOPPED) {
                syncAvailability()
                return
            }
            _state.value = BleEngineState.STOPPING
            radioBridge.stopRadio()
            peerRegistry.clear()
            reassembler.clearAll()
            _state.value = BleEngineState.STOPPED
            syncAvailability()
        }
    }

    /**
     * Sends an opaque wire frame to [peerToken] (or broadcasts to all connected BLE peers when null).
     * Never inspects, parses, or mutates [frame].
     */
    public suspend fun send(
        frame: ByteArray,
        peerToken: String? = null,
    ): BleSendOutcome {
        val immutableCopy = frame.copyOf()
        val validationError = validateFrame(immutableCopy)
        return when {
            validationError != null -> validationError
            _state.value != BleEngineState.RUNNING || !_isAvailable.value -> BleSendOutcome.Unavailable
            else -> transmitFrame(immutableCopy, peerToken)
        }
    }

    private fun validateFrame(frame: ByteArray): BleSendOutcome? =
        when {
            frame.isEmpty() -> BleSendOutcome.PermanentFailure("Frame must not be empty")
            frame.size > maxPayloadBytes ->
                BleSendOutcome.PermanentFailure("Frame size ${frame.size} exceeds maxPayloadBytes $maxPayloadBytes")
            else -> null
        }

    private suspend fun transmitFrame(
        frame: ByteArray,
        peerToken: String?,
    ): BleSendOutcome {
        val targets =
            if (peerToken != null) {
                if (peerRegistry.connectedPeers().contains(peerToken)) listOf(peerToken) else emptyList()
            } else {
                peerRegistry.connectedPeers().toList()
            }
        return if (targets.isEmpty()) {
            BleSendOutcome.Unavailable
        } else {
            val anyDelivered = targets.count { target -> sendToSinglePeer(target, frame) } > 0
            when {
                _state.value != BleEngineState.RUNNING -> BleSendOutcome.Unavailable
                anyDelivered -> BleSendOutcome.Sent
                else -> BleSendOutcome.TransientFailure("BLE GATT write failed for target peer(s)")
            }
        }
    }

    private suspend fun sendToSinglePeer(
        target: String,
        frame: ByteArray,
    ): Boolean {
        val mutex = peerSendMutexes.computeIfAbsent(target) { Mutex() }
        return mutex.withLock {
            val mtu = peerRegistry.negotiatedMtuFor(target)
            val linkFrameId = linkFrameCounter.getAndIncrement() and 0xFFFF
            val chunks = BleLinkFrameCodec.segment(linkFrameId, frame, mtu)
            var allWritten = true
            for (chunk in chunks) {
                if (_state.value != BleEngineState.RUNNING || !radioBridge.writeChunk(target, chunk)) {
                    allWritten = false
                    break
                }
            }
            allWritten
        }
    }

    private fun syncAvailability() {
        val peers = peerRegistry.connectedPeers()
        _connectedPeers.value = peers
        val reason =
            when {
                _state.value == BleEngineState.STOPPED || _state.value == BleEngineState.STOPPING ->
                    BleUnavailabilityReason.STOPPED
                _state.value == BleEngineState.ERROR -> BleUnavailabilityReason.ERROR
                !permissionsGrantedFlag -> BleUnavailabilityReason.PERMISSION_MISSING
                !radioEnabledFlag -> BleUnavailabilityReason.RADIO_DISABLED
                peers.isEmpty() -> BleUnavailabilityReason.NO_PEERS
                else -> BleUnavailabilityReason.NONE
            }
        _unavailabilityReason.value = reason
        _isAvailable.value = _state.value == BleEngineState.RUNNING && reason == BleUnavailabilityReason.NONE
        observer?.onStateSynced()
    }
}
