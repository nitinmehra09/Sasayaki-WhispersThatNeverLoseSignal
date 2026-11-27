package com.omnimesh.simulator

import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.SystemOmniClock
import com.omnimesh.core.envelope.ProtocolConstants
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Link impairments between two virtual nodes in [VirtualMeshNetwork].
 */
public data class LinkProfile(
    val dropProbability: Double = 0.0,
    val duplicateProbability: Double = 0.0,
    val minLatencyMs: Long = 0L,
    val maxLatencyMs: Long = 0L,
)

/**
 * Controllable virtual multi-node network for Phase 1–5 routing & DTN simulation (`A1.2`).
 * Supports arbitrary graph topologies (e.g., linear A–B–C with A/C out of range),
 * packet loss, duplication, latency, reordering, and dynamic partition/reconnection.
 */
public class VirtualMeshNetwork(
    private val scope: CoroutineScope,
    private val clock: OmniClock = SystemOmniClock,
    private val random: Random = Random(42),
) {
    private val nodes = LinkedHashMap<PeerId, FakeTransport>()
    private val links = LinkedHashMap<Pair<PeerId, PeerId>, LinkProfile>()

    public fun createNodeTransport(
        peerId: PeerId,
        transportId: TransportId = TransportId.FAKE,
        category: TransportCategory = TransportCategory.VIRTUAL,
        maxPayloadBytes: Int = ProtocolConstants.MAX_V1_FRAME_BYTES,
        cost: TransportCost =
            TransportCost(
                latencyClass = LatencyClass.FAST,
                batteryImpact = ImpactLevel.LOW,
                privacyExposure = PrivacyExposure.LOCAL_PROXIMITY,
                metered = false,
            ),
    ): FakeTransport {
        val transport = FakeTransport(this, peerId, transportId, category, maxPayloadBytes, cost)
        nodes[peerId] = transport
        refreshAllPeerTables()
        return transport
    }

    public fun connectBidirectional(
        a: PeerId,
        b: PeerId,
        profile: LinkProfile = LinkProfile(),
    ) {
        links[a to b] = profile
        links[b to a] = profile
        refreshAllPeerTables()
    }

    public fun disconnectBidirectional(
        a: PeerId,
        b: PeerId,
    ) {
        links.remove(a to b)
        links.remove(b to a)
        refreshAllPeerTables()
    }

    internal fun neighborsOf(peerId: PeerId): Set<PeerId> =
        links.keys
            .filter { (src, dst) -> src == peerId && nodes[dst]?.state?.value == TransportState.RUNNING }
            .map { it.second }
            .toSet()

    internal fun refreshAllPeerTables() {
        for ((id, transport) in nodes) {
            if (transport.state.value == TransportState.RUNNING) {
                transport.updateConnectedPeers(neighborsOf(id))
            } else {
                transport.updateConnectedPeers(emptySet())
            }
        }
    }

    internal suspend fun transmit(
        from: PeerId,
        target: PeerId?,
        frame: ByteArray,
    ): SendResult {
        val recipients = resolveRecipients(from, target)
        return if (recipients.isEmpty()) {
            SendResult.TransientFailure("No reachable peer for ${target?.value ?: "broadcast"}")
        } else {
            val payloadCopy = frame.copyOf()
            for ((_, dstNode, profile) in recipients) {
                if (profile.dropProbability > 0.0 && random.nextDouble() < profile.dropProbability) {
                    continue
                }
                deliverOne(from, dstNode, payloadCopy, profile)
                if (profile.duplicateProbability > 0.0 && random.nextDouble() < profile.duplicateProbability) {
                    deliverOne(from, dstNode, payloadCopy, profile)
                }
            }
            SendResult.Sent
        }
    }

    private fun resolveRecipients(
        from: PeerId,
        target: PeerId?,
    ): List<Triple<PeerId, FakeTransport, LinkProfile>> =
        if (target != null) {
            val profile = links[from to target]
            val dstNode = nodes[target]
            if (profile != null && dstNode != null && dstNode.state.value == TransportState.RUNNING) {
                listOf(Triple(target, dstNode, profile))
            } else {
                emptyList()
            }
        } else {
            neighborsOf(from).mapNotNull { dst ->
                val dstNode = nodes[dst]
                val profile = links[from to dst]
                if (dstNode != null && profile != null) Triple(dst, dstNode, profile) else null
            }
        }

    private suspend fun deliverOne(
        from: PeerId,
        dstNode: FakeTransport,
        payloadCopy: ByteArray,
        profile: LinkProfile,
    ) {
        val delayMs =
            if (profile.maxLatencyMs > profile.minLatencyMs) {
                random.nextLong(profile.minLatencyMs, profile.maxLatencyMs + 1)
            } else {
                profile.minLatencyMs
            }

        if (delayMs <= 0L) {
            dstNode.deliverInbound(
                InboundFrame(
                    transportId = dstNode.id,
                    bytes = payloadCopy,
                    fromPeer = from,
                    receivedAtMonotonicMs = clock.nowMonotonicMs(),
                    receivedAtWallMs = clock.nowWallMs(),
                ),
            )
        } else {
            scope.launch {
                delay(delayMs)
                dstNode.deliverInbound(
                    InboundFrame(
                        transportId = dstNode.id,
                        bytes = payloadCopy,
                        fromPeer = from,
                        receivedAtMonotonicMs = clock.nowMonotonicMs(),
                        receivedAtWallMs = clock.nowWallMs(),
                    ),
                )
            }
        }
    }
}

/**
 * In-memory virtual [Transport] passing all shared Transport Conformance Suite checks (`TC-01`..`TC-10`).
 */
public class FakeTransport(
    private val network: VirtualMeshNetwork,
    public val localPeerId: PeerId,
    override val id: TransportId = TransportId.FAKE,
    override val category: TransportCategory = TransportCategory.VIRTUAL,
    private val maxFrameBytes: Int = ProtocolConstants.MAX_V1_FRAME_BYTES,
    private val cost: TransportCost =
        TransportCost(
            latencyClass = LatencyClass.FAST,
            batteryImpact = ImpactLevel.LOW,
            privacyExposure = PrivacyExposure.LOCAL_PROXIMITY,
            metered = false,
        ),
) : Transport {
    private val _state = MutableStateFlow(TransportState.STOPPED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _isAvailable = MutableStateFlow(false)
    override val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _unavailabilityReason = MutableStateFlow(TransportUnavailabilityReason.STOPPED)
    override val unavailabilityReason: StateFlow<TransportUnavailabilityReason> = _unavailabilityReason.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<PeerId>>(emptySet())
    override val connectedPeers: StateFlow<Set<PeerId>> = _connectedPeers.asStateFlow()

    private val _inboundFrames = MutableSharedFlow<InboundFrame>(extraBufferCapacity = 256)
    override val inboundFrames: SharedFlow<InboundFrame> = _inboundFrames.asSharedFlow()

    override fun maxPayloadBytes(): Int = maxFrameBytes

    override fun estimatedCost(): TransportCost = cost

    override suspend fun start() {
        if (_state.value == TransportState.RUNNING) return
        _state.value = TransportState.STARTING
        _state.value = TransportState.RUNNING
        _isAvailable.value = true
        _unavailabilityReason.value = TransportUnavailabilityReason.NONE
        network.refreshAllPeerTables()
    }

    override suspend fun stop() {
        if (_state.value == TransportState.STOPPED) return
        _state.value = TransportState.STOPPING
        _isAvailable.value = false
        _unavailabilityReason.value = TransportUnavailabilityReason.STOPPED
        _connectedPeers.value = emptySet()
        _state.value = TransportState.STOPPED
        network.refreshAllPeerTables()
    }

    override suspend fun send(
        frame: ByteArray,
        peer: PeerId?,
    ): SendResult =
        when {
            _state.value != TransportState.RUNNING || !_isAvailable.value -> SendResult.Unavailable
            frame.isEmpty() || frame.size > maxFrameBytes ->
                SendResult.PermanentFailure("Invalid frame size: ${frame.size} (max $maxFrameBytes)")

            else -> network.transmit(localPeerId, peer, frame)
        }

    internal fun updateConnectedPeers(peers: Set<PeerId>) {
        _connectedPeers.value = peers
    }

    internal suspend fun deliverInbound(frame: InboundFrame) {
        if (_state.value == TransportState.RUNNING) {
            _inboundFrames.emit(frame)
        }
    }
}
