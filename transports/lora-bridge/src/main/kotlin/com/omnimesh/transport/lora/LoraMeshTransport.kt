package com.omnimesh.transport.lora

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
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Full [Transport] adapter for Phase 5 LoRa / Meshtastic (`BLE -> LoRa -> BLE` multi-hop capable).
 *
 * Sub-segments opaque OmniMesh wire frames (`<= 480 B`) into `<= 200 B` LoRa private-app chunks
 * (4-byte chunk header + `<= 196 B` payload) over [MeshtasticBridgeAdapter], reassembles complete
 * opaque frames on receive, and strictly enforces region selection and packet bounds.
 */
public class LoraMeshTransport(
    public val adapter: MeshtasticBridgeAdapter,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : Transport {
    override val id: TransportId = TransportId.LORA
    override val category: TransportCategory = TransportCategory.LOCAL_RADIO

    private val frameCounter = AtomicInteger(1)
    private val assemblies = ConcurrentHashMap<Int, Array<ByteArray?>>()

    private val _state = MutableStateFlow(TransportState.STOPPED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _isAvailable = MutableStateFlow(false)
    override val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _unavailabilityReason = MutableStateFlow(TransportUnavailabilityReason.STOPPED)
    override val unavailabilityReason: StateFlow<TransportUnavailabilityReason> = _unavailabilityReason.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<PeerId>>(emptySet())
    override val connectedPeers: StateFlow<Set<PeerId>> = _connectedPeers.asStateFlow()

    private val _inboundFrames = MutableSharedFlow<InboundFrame>(extraBufferCapacity = 64)
    override val inboundFrames: SharedFlow<InboundFrame> = _inboundFrames.asSharedFlow()

    override fun maxPayloadBytes(): Int = MAX_OMNIMESH_FRAME_BYTES

    override fun estimatedCost(): TransportCost =
        TransportCost(
            latencyClass = LatencyClass.SLOW,
            batteryImpact = ImpactLevel.LOW,
            privacyExposure = PrivacyExposure.LOCAL_PROXIMITY,
            metered = false,
            isOneWay = false,
        )

    public fun syncStatus() {
        val status = adapter.status.value
        val paired = status.pairedNodeName != null && status.linkMedium != LoraLinkMedium.NONE
        val ready = _state.value == TransportState.RUNNING && paired && status.region != LoraRegion.UNSET
        _connectedPeers.value = if (ready) setOf(PeerId("lora:${status.pairedNodeName}")) else emptySet()
        _isAvailable.value = ready
        _unavailabilityReason.value =
            when {
                _state.value != TransportState.RUNNING -> TransportUnavailabilityReason.STOPPED
                !paired -> TransportUnavailabilityReason.NO_PEERS
                status.region == LoraRegion.UNSET -> TransportUnavailabilityReason.RADIO_DISABLED
                else -> TransportUnavailabilityReason.NONE
            }
    }

    override suspend fun start() {
        _state.value = TransportState.RUNNING
        syncStatus()
    }

    override suspend fun stop() {
        _state.value = TransportState.STOPPED
        assemblies.clear()
        syncStatus()
    }

    override suspend fun send(
        frame: ByteArray,
        peer: PeerId?,
    ): SendResult {
        syncStatus()
        return when {
            frame.isEmpty() || frame.size > MAX_OMNIMESH_FRAME_BYTES ->
                SendResult.PermanentFailure("LoRa frame size ${frame.size} outside 1..$MAX_OMNIMESH_FRAME_BYTES")
            !_isAvailable.value -> SendResult.Unavailable
            else -> sendSegmentedOverLora(frame)
        }
    }

    /**
     * Ingests a `<= 200 B` Meshtastic `PRIVATE_APP (256)` packet received from the hardware radio,
     * reassembles all LoRa chunks, and emits the opaque OmniMesh wire frame to [inboundFrames].
     */
    public fun onInboundLoraPacket(
        packetBytes: ByteArray,
        peerHint: String = "lora-mesh",
    ): Boolean {
        val hasHeader = _state.value == TransportState.RUNNING && packetBytes.size > CHUNK_HEADER_BYTES
        return if (!hasHeader) {
            false
        } else {
            val linkId = ((packetBytes[0].toInt() and 0xFF) shl 8) or (packetBytes[1].toInt() and 0xFF)
            val idx = packetBytes[2].toInt() and 0xFF
            val total = packetBytes[3].toInt() and 0xFF
            if (total in 1..MAX_CHUNKS && idx in 0 until total) {
                val payload = packetBytes.copyOfRange(CHUNK_HEADER_BYTES, packetBytes.size)
                assembleChunkIfReady(linkId, idx, total, payload, peerHint)
            } else {
                false
            }
        }
    }

    private fun assembleChunkIfReady(
        linkId: Int,
        idx: Int,
        total: Int,
        payload: ByteArray,
        peerHint: String,
    ): Boolean {
        val slots = assemblies.computeIfAbsent(linkId) { arrayOfNulls(total) }
        val complete =
            if (slots.size != total) {
                false
            } else {
                slots[idx] = payload
                slots.all { it != null }
            }
        if (complete) {
            assemblies.remove(linkId)
            val combined = ByteArrayOutputStream()
            slots.forEach { combined.write(requireNotNull(it)) }
            val now = clockMs()
            _inboundFrames.tryEmit(
                InboundFrame(
                    transportId = TransportId.LORA,
                    bytes = combined.toByteArray(),
                    fromPeer = PeerId(peerHint),
                    receivedAtMonotonicMs = now,
                    receivedAtWallMs = now,
                ),
            )
        }
        return complete
    }

    private suspend fun sendSegmentedOverLora(frame: ByteArray): SendResult {
        val linkId = frameCounter.getAndIncrement() and 0xFFFF
        val totalChunks = (frame.size + MAX_DATA_PER_CHUNK - 1) / MAX_DATA_PER_CHUNK
        var failureReason: String? = null
        var offset = 0
        for (idx in 0 until totalChunks) {
            val sliceLen = minOf(MAX_DATA_PER_CHUNK, frame.size - offset)
            val packet = ByteArray(CHUNK_HEADER_BYTES + sliceLen)
            packet[0] = ((linkId ushr 8) and 0xFF).toByte()
            packet[1] = (linkId and 0xFF).toByte()
            packet[2] = idx.toByte()
            packet[3] = totalChunks.toByte()
            frame.copyInto(
                destination = packet,
                destinationOffset = CHUNK_HEADER_BYTES,
                startIndex = offset,
                endIndex = offset + sliceLen,
            )
            offset += sliceLen
            when (val res = adapter.sendEncryptedPacket(packet)) {
                LoraSendResult.QueuedToRadio -> Unit
                is LoraSendResult.Rejected -> {
                    failureReason = res.reason
                    break
                }
            }
        }
        return if (failureReason == null) SendResult.Sent else SendResult.TransientFailure(failureReason)
    }

    public companion object {
        private const val CHUNK_HEADER_BYTES: Int = 4
        private const val MAX_DATA_PER_CHUNK: Int = MeshtasticBridgeAdapter.MAX_LORA_PACKET_BYTES - CHUNK_HEADER_BYTES
        private const val MAX_CHUNKS: Int = 4
        private const val MAX_OMNIMESH_FRAME_BYTES: Int = 480
    }
}
