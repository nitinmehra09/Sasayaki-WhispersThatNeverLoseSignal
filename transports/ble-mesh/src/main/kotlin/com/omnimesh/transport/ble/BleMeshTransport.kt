package com.omnimesh.transport.ble

import com.omnimesh.core.transport.ImpactLevel
import com.omnimesh.core.transport.InboundFrame
import com.omnimesh.core.transport.LatencyClass
import com.omnimesh.core.transport.PeerId
import com.omnimesh.core.transport.PrivacyExposure
import com.omnimesh.core.transport.SendResult
import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportCategory
import com.omnimesh.core.transport.TransportCost
import com.omnimesh.core.transport.TransportId
import com.omnimesh.core.transport.TransportState
import com.omnimesh.core.transport.TransportUnavailabilityReason
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Real [Transport] adapter for Android BLE Mesh (`B1.2` / `AB1.1`), wrapping [BleRawFrameEngine]
 * behind the shared pure-Kotlin contract in `:core` (`docs/transport-contract.md`).
 *
 * Strictly treats all payloads as opaque wire frames (`<= 480 B`), enforces rotating ephemeral
 * advertising IDs (`T-17`), and exposes non-fatal permission/radio availability states.
 */
public class BleMeshTransport(
    private val engine: BleRawFrameEngine,
) : Transport {
    public constructor(
        radioBridge: BleRadioBridge,
        maxPayloadBytes: Int = BleMeshTransportModule.DEFAULT_MAX_PAYLOAD_BYTES,
        peerRegistry: BleEphemeralPeerRegistry = BleEphemeralPeerRegistry(),
    ) : this(
        BleRawFrameEngine(
            radioBridge = radioBridge,
            maxPayloadBytes = maxPayloadBytes,
            peerRegistry = peerRegistry,
        ),
    )

    override val id: TransportId = TransportId.BLE
    override val category: TransportCategory = TransportCategory.LOCAL_RADIO

    private val _state = MutableStateFlow(mapState(engine.state.value))
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _isAvailable = MutableStateFlow(engine.isAvailable.value)
    override val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _unavailabilityReason = MutableStateFlow(mapReason(engine.unavailabilityReason.value))
    override val unavailabilityReason: StateFlow<TransportUnavailabilityReason> = _unavailabilityReason.asStateFlow()

    private val _connectedPeers = MutableStateFlow(mapPeers(engine.connectedPeers.value))
    override val connectedPeers: StateFlow<Set<PeerId>> = _connectedPeers.asStateFlow()

    private val _inboundFrames = MutableSharedFlow<InboundFrame>(extraBufferCapacity = 64)
    override val inboundFrames: SharedFlow<InboundFrame> = _inboundFrames.asSharedFlow()

    init {
        engine.observer =
            object : BleEngineObserver {
                override fun onStateSynced() {
                    syncMappedState()
                }

                override fun onFrameReceived(frame: BleRawInboundFrame) {
                    _inboundFrames.tryEmit(
                        InboundFrame(
                            transportId = TransportId.BLE,
                            bytes = frame.bytes,
                            fromPeer = PeerId(frame.fromPeerToken),
                            receivedAtMonotonicMs = frame.receivedAtMonotonicMs,
                            receivedAtWallMs = frame.receivedAtWallMs,
                        ),
                    )
                }
            }
        syncMappedState()
    }

    override fun maxPayloadBytes(): Int = engine.maxPayloadBytes

    override fun estimatedCost(): TransportCost =
        TransportCost(
            latencyClass = LatencyClass.FAST,
            batteryImpact = ImpactLevel.MEDIUM,
            privacyExposure = PrivacyExposure.LOCAL_PROXIMITY,
            metered = false,
            isOneWay = false,
        )

    override suspend fun start() {
        engine.start()
        syncMappedState()
    }

    public suspend fun refreshRadioIfNeeded() {
        engine.refreshRadioIfNeeded()
        syncMappedState()
    }

    override suspend fun stop() {
        engine.stop()
        syncMappedState()
    }

    override suspend fun send(
        frame: ByteArray,
        peer: PeerId?,
    ): SendResult =
        when (val outcome = engine.send(frame, peer?.value)) {
            BleSendOutcome.Sent -> SendResult.Sent
            BleSendOutcome.Unavailable -> SendResult.Unavailable
            is BleSendOutcome.TransientFailure -> SendResult.TransientFailure(outcome.reason)
            is BleSendOutcome.PermanentFailure -> SendResult.PermanentFailure(outcome.reason)
        }

    private fun syncMappedState() {
        _state.value = mapState(engine.state.value)
        _isAvailable.value = engine.isAvailable.value
        _unavailabilityReason.value = mapReason(engine.unavailabilityReason.value)
        _connectedPeers.value = mapPeers(engine.connectedPeers.value)
    }

    private fun mapPeers(tokens: Set<String>): Set<PeerId> =
        tokens.filter { it.isNotBlank() }.map { PeerId(it) }.toSet()

    private fun mapState(engineState: BleEngineState): TransportState =
        when (engineState) {
            BleEngineState.STOPPED -> TransportState.STOPPED
            BleEngineState.STARTING -> TransportState.STARTING
            BleEngineState.RUNNING -> TransportState.RUNNING
            BleEngineState.STOPPING -> TransportState.STOPPING
            BleEngineState.ERROR -> TransportState.ERROR
        }

    private fun mapReason(reason: BleUnavailabilityReason): TransportUnavailabilityReason =
        when (reason) {
            BleUnavailabilityReason.NONE -> TransportUnavailabilityReason.NONE
            BleUnavailabilityReason.STOPPED -> TransportUnavailabilityReason.STOPPED
            BleUnavailabilityReason.PERMISSION_MISSING -> TransportUnavailabilityReason.PERMISSION_MISSING
            BleUnavailabilityReason.RADIO_DISABLED -> TransportUnavailabilityReason.RADIO_DISABLED
            BleUnavailabilityReason.NO_PEERS -> TransportUnavailabilityReason.NO_PEERS
            BleUnavailabilityReason.ERROR -> TransportUnavailabilityReason.ERROR
        }
}
