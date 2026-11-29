package com.omnimesh.transport.wifi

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Automatic zero-configuration local Wi-Fi / Hotspot / Wi-Fi Direct [Transport] (`TransportId.WIFI`).
 *
 * Enables seamless "just hit Send" delivery between nearby OmniMesh phones sharing any local Wi-Fi
 * network, mobile hotspot, or Wi-Fi Direct group without requiring manual pipe selection:
 * - Broadcasts a tiny 16-byte ephemeral UDP beacon (`OMLAN1` + 8-byte random token + TCP port) on
 *   local IPv4 broadcast addresses only (zero internet servers, zero DNS, works with Internet Mode OFF).
 * - Automatically delivers opaque encrypted OmniMesh wire frames (`<= 480 B`) over local TCP sockets.
 */
@Suppress("TooManyFunctions")
public class LanAutoMeshTransport(
    private val udpPort: Int = DEFAULT_DISCOVERY_UDP_PORT,
    private val tcpPort: Int = DEFAULT_FRAME_TCP_PORT,
    private val enableUdpDiscovery: Boolean = true,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : Transport {
    private data class DiscoveredLanPeer(
        val token: String,
        val host: String,
        val port: Int,
        val lastSeenMs: Long,
    )

    override val id: TransportId = TransportId.WIFI
    override val category: TransportCategory = TransportCategory.LOCAL_RADIO

    private val localTokenHex: String =
        ByteArray(8)
            .also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }

    private val peersByToken = ConcurrentHashMap<String, DiscoveredLanPeer>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null
    private var acceptJob: Job? = null
    private var udpListenJob: Job? = null
    private var beaconJob: Job? = null

    private val _state = MutableStateFlow(TransportState.STOPPED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _isAvailable = MutableStateFlow(false)
    override val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _unavailabilityReason = MutableStateFlow(TransportUnavailabilityReason.STOPPED)
    override val unavailabilityReason: StateFlow<TransportUnavailabilityReason> = _unavailabilityReason.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<PeerId>>(emptySet())
    override val connectedPeers: StateFlow<Set<PeerId>> = _connectedPeers.asStateFlow()

    private val _inboundFrames = MutableSharedFlow<InboundFrame>(extraBufferCapacity = 128)
    override val inboundFrames: SharedFlow<InboundFrame> = _inboundFrames.asSharedFlow()

    public val boundTcpPort: Int
        get() = serverSocket?.localPort ?: -1

    override fun maxPayloadBytes(): Int = MAX_WIRE_FRAME_BYTES

    override fun estimatedCost(): TransportCost =
        TransportCost(
            latencyClass = LatencyClass.FAST,
            batteryImpact = ImpactLevel.LOW,
            privacyExposure = PrivacyExposure.LOCAL_PROXIMITY,
            metered = false,
            isOneWay = false,
        )

    override suspend fun start() {
        if (_state.value == TransportState.RUNNING) return
        _state.value = TransportState.STARTING
        val tcp = openTcpServer()
        if (tcp == null) {
            _state.value = TransportState.RUNNING
            syncAvailability()
            return
        }
        serverSocket = tcp
        acceptJob = scope.launch { acceptLoop(tcp) }
        if (enableUdpDiscovery) {
            startUdpDiscovery(tcp.localPort)
        }
        _state.value = TransportState.RUNNING
        syncAvailability()
    }

    override suspend fun stop() {
        if (_state.value == TransportState.STOPPED) return
        _state.value = TransportState.STOPPING
        acceptJob?.cancel()
        udpListenJob?.cancel()
        beaconJob?.cancel()
        acceptJob = null
        udpListenJob = null
        beaconJob = null
        runCatching { serverSocket?.close() }
        runCatching { udpSocket?.close() }
        serverSocket = null
        udpSocket = null
        peersByToken.clear()
        _state.value = TransportState.STOPPED
        syncAvailability()
    }

    /**
     * Registers a known local LAN/Wi-Fi-Direct peer directly (used for Wi-Fi Direct group owners & tests).
     */
    public fun registerDirectPeer(
        peerToken: String,
        host: String,
        port: Int,
    ) {
        if (peerToken.isBlank() || peerToken == localTokenHex) return
        peersByToken[peerToken] = DiscoveredLanPeer(peerToken, host, port, clockMs())
        syncAvailability()
    }

    override suspend fun send(
        frame: ByteArray,
        peer: PeerId?,
    ): SendResult {
        pruneStalePeers()
        return when {
            frame.isEmpty() || frame.size > MAX_WIRE_FRAME_BYTES ->
                SendResult.PermanentFailure("LAN frame size ${frame.size} outside 1..$MAX_WIRE_FRAME_BYTES")
            _state.value != TransportState.RUNNING -> SendResult.Unavailable
            else -> dispatchToTargets(frame.copyOf(), peer)
        }
    }

    private suspend fun dispatchToTargets(
        frame: ByteArray,
        peer: PeerId?,
    ): SendResult =
        withContext(Dispatchers.IO) {
            val targets =
                if (peer != null) {
                    peersByToken[peer.value]?.let { listOf(it) }.orEmpty()
                } else {
                    peersByToken.values.toList()
                }
            if (targets.isEmpty()) {
                SendResult.Unavailable
            } else {
                val delivered = targets.count { target -> sendFrameOverTcp(target, frame) }
                if (delivered > 0) SendResult.Sent else SendResult.TransientFailure("LAN TCP send failed")
            }
        }

    private fun sendFrameOverTcp(
        target: DiscoveredLanPeer,
        frame: ByteArray,
    ): Boolean =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(target.host, target.port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val out = DataOutputStream(socket.getOutputStream())
                val tokenBytes = localTokenHex.toByteArray(Charsets.US_ASCII)
                out.writeInt(FRAME_MAGIC)
                out.writeShort(tokenBytes.size)
                out.write(tokenBytes)
                out.writeInt(frame.size)
                out.write(frame)
                out.flush()
            }
            true
        }.getOrElse {
            peersByToken.remove(target.token)
            syncAvailability()
            false
        }

    private fun openTcpServer(): ServerSocket? =
        runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(tcpPort))
            }
        }.getOrNull() ?: runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
        }.getOrNull()

    private suspend fun acceptLoop(server: ServerSocket) {
        while (scope.isActive && !server.isClosed) {
            val client = runCatching { server.accept() }.getOrNull() ?: break
            scope.launch { handleInboundClient(client) }
        }
    }

    private fun handleInboundClient(socket: Socket) {
        runCatching {
            socket.use { client ->
                client.soTimeout = SOCKET_TIMEOUT_MS
                val input = DataInputStream(client.getInputStream())
                val magic = input.readInt()
                val tokenLen = input.readUnsignedShort()
                val validTokenLen = magic == FRAME_MAGIC && tokenLen in 1..64
                if (validTokenLen) {
                    val token = ByteArray(tokenLen).also { input.readFully(it) }.toString(Charsets.US_ASCII)
                    val len = input.readInt()
                    if (len in 1..MAX_WIRE_FRAME_BYTES) {
                        val bytes = ByteArray(len).also { input.readFully(it) }
                        val now = clockMs()
                        _inboundFrames.tryEmit(
                            InboundFrame(
                                transportId = TransportId.WIFI,
                                bytes = bytes,
                                fromPeer = PeerId(token),
                                receivedAtMonotonicMs = now,
                                receivedAtWallMs = now,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun startUdpDiscovery(actualTcpPort: Int) {
        val sock =
            runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1_500
                    bind(InetSocketAddress(udpPort))
                }
            }.getOrNull() ?: return
        udpSocket = sock
        udpListenJob = scope.launch { udpReceiveLoop(sock) }
        beaconJob = scope.launch { udpBeaconLoop(sock, actualTcpPort) }
    }

    private suspend fun udpReceiveLoop(sock: DatagramSocket) {
        val buf = ByteArray(64)
        while (scope.isActive && !sock.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            val received = runCatching { sock.receive(packet) }.isSuccess
            if (received && packet.length >= BEACON_SIZE) {
                parseBeacon(packet)
            }
        }
    }

    private fun parseBeacon(packet: DatagramPacket) {
        val data = packet.data
        val isMagic = BEACON_MAGIC.indices.all { i -> data[i] == BEACON_MAGIC[i] }
        if (!isMagic) return
        val remoteToken = data.copyOfRange(6, 14).joinToString("") { "%02x".format(it) }
        val remotePort = ((data[14].toInt() and 0xFF) shl 8) or (data[15].toInt() and 0xFF)
        val remoteHost = packet.address?.hostAddress
        if (remoteToken != localTokenHex && remoteHost != null && remotePort in 1..65_535) {
            peersByToken[remoteToken] = DiscoveredLanPeer(remoteToken, remoteHost, remotePort, clockMs())
            syncAvailability()
        }
    }

    private suspend fun udpBeaconLoop(
        sock: DatagramSocket,
        actualTcpPort: Int,
    ) {
        val beacon = buildBeaconBytes(actualTcpPort)
        while (scope.isActive && !sock.isClosed) {
            pruneStalePeers()
            for (bcast in localBroadcastAddresses()) {
                runCatching {
                    sock.send(DatagramPacket(beacon, beacon.size, bcast, udpPort))
                }
            }
            delay(BEACON_INTERVAL_MS)
        }
    }

    private fun buildBeaconBytes(actualTcpPort: Int): ByteArray {
        val tokenBytes = localTokenHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return ByteBuffer
            .allocate(BEACON_SIZE)
            .put(BEACON_MAGIC)
            .put(tokenBytes)
            .putShort(actualTcpPort.toShort())
            .array()
    }

    private fun localBroadcastAddresses(): List<InetAddress> =
        runCatching {
            val out = LinkedHashSet<InetAddress>()
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in ifaces) {
                if (iface.isUp && !iface.isLoopback) {
                    iface.interfaceAddresses
                        .mapNotNull { it.broadcast }
                        .filter { it is Inet4Address }
                        .forEach { out.add(it) }
                }
            }
            if (out.isEmpty()) {
                out.add(InetAddress.getByName("255.255.255.255"))
            }
            out.toList()
        }.getOrDefault(emptyList())

    private fun pruneStalePeers() {
        val cutoff = clockMs() - PEER_TTL_MS
        val removed = peersByToken.entries.removeIf { it.value.lastSeenMs < cutoff }
        if (removed) syncAvailability()
    }

    private fun syncAvailability() {
        val peers = peersByToken.keys.map { PeerId(it) }.toSet()
        _connectedPeers.value = peers
        val running = _state.value == TransportState.RUNNING
        _isAvailable.value = running && peers.isNotEmpty()
        _unavailabilityReason.value =
            when {
                !running -> TransportUnavailabilityReason.STOPPED
                peers.isEmpty() -> TransportUnavailabilityReason.NO_PEERS
                else -> TransportUnavailabilityReason.NONE
            }
    }

    public companion object {
        public const val DEFAULT_DISCOVERY_UDP_PORT: Int = 49_153
        public const val DEFAULT_FRAME_TCP_PORT: Int = 49_154
        public const val MAX_WIRE_FRAME_BYTES: Int = 480
        private const val FRAME_MAGIC: Int = 0x4F4D4C31 // "OML1"
        private const val BEACON_SIZE: Int = 16
        private const val BEACON_INTERVAL_MS: Long = 3_000L
        private const val PEER_TTL_MS: Long = 15_000L
        private const val CONNECT_TIMEOUT_MS: Int = 2_000
        private const val SOCKET_TIMEOUT_MS: Int = 3_000
        private val BEACON_MAGIC = "OMLAN1".toByteArray(Charsets.US_ASCII)
    }
}
