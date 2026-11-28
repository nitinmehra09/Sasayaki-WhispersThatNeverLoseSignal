package com.omnimesh.transport.nostr

import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.SystemOmniClock
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.transport.ImpactLevel
import com.omnimesh.core.transport.InboundFrame
import com.omnimesh.core.transport.LatencyClass
import com.omnimesh.core.transport.NostrSubscriptionConfig
import com.omnimesh.core.transport.NostrTransportControl
import com.omnimesh.core.transport.PeerId
import com.omnimesh.core.transport.PrivacyExposure
import com.omnimesh.core.transport.SendResult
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Opt-in Nostr internet [NostrTransportControl] adapter (`A1.4`) with Phase 7 [NostrLinkProfile] support.
 *
 * Security invariants:
 * - Defaults to [InternetMode.OFF]: ZERO sockets, ZERO DNS lookups, ZERO sends/receives.
 * - Throwaway secp256k1 BIP-340 key per published event.
 * - Immediate socket/subscription shutdown on [stop] or `configure(OFF)`.
 * - Enforces [NostrLinkProfile.SATELLITE_SLOW_LINK] (disables bridging & large payloads while honoring opt-in).
 */
public class NostrTransport(
    private val clock: OmniClock = SystemOmniClock,
    private val codec: NostrEventCodec = NostrEventCodec(),
    private val allowCleartextWsForTests: Boolean = false,
    initialProfile: NostrLinkProfile = NostrLinkProfile.STANDARD,
    private val relayUrlRewriterForTests: (String) -> String = { it },
) : NostrTransportControl {
    override val id: TransportId = TransportId.INTERNET_NOSTR
    override val category: TransportCategory = TransportCategory.INTERNET

    private val mutex = Mutex()
    private val socketGeneration = AtomicLong(0L)
    private val activeGenerations = ConcurrentHashMap<String, Long>()
    private val activeSockets = ConcurrentHashMap<String, WebSocket>()
    private val connectedRelays = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var config: NostrSubscriptionConfig = NostrSubscriptionConfig()

    @Volatile
    private var profile: NostrLinkProfile = initialProfile

    private var defaultSendTag: String = NostrEventCodec.BRIDGE_ROUTING_TAG

    private var httpClient: OkHttpClient = buildClient(initialProfile)

    private val _state = MutableStateFlow(TransportState.STOPPED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _isAvailable = MutableStateFlow(false)
    override val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _unavailabilityReason = MutableStateFlow(TransportUnavailabilityReason.INTERNET_DISABLED)
    override val unavailabilityReason: StateFlow<TransportUnavailabilityReason> = _unavailabilityReason.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<PeerId>>(emptySet())
    override val connectedPeers: StateFlow<Set<PeerId>> = _connectedPeers.asStateFlow()

    private val _inboundFrames = MutableSharedFlow<InboundFrame>(extraBufferCapacity = 256)
    override val inboundFrames: SharedFlow<InboundFrame> = _inboundFrames.asSharedFlow()

    public fun currentProfile(): NostrLinkProfile = profile

    /**
     * Re-attempts connecting any configured relays that dropped while Internet Mode is active.
     * Strictly no-op when [InternetMode.OFF].
     */
    public suspend fun reconnectIfNeeded() {
        mutex.withLock {
            if (_state.value == TransportState.RUNNING && config.mode != InternetMode.OFF) {
                reconnectRelaysLocked()
            }
        }
    }

    /**
     * Switches between [NostrLinkProfile.STANDARD] and [NostrLinkProfile.SATELLITE_SLOW_LINK] (Phase 7).
     * Never opens sockets while [InternetMode.OFF].
     */
    public suspend fun setLinkProfile(newProfile: NostrLinkProfile) {
        mutex.withLock {
            profile = newProfile
            httpClient = buildClient(newProfile)
            if (_state.value == TransportState.RUNNING && config.mode != InternetMode.OFF) {
                resubscribeAllLocked()
            }
        }
    }

    /** Optional default routing tag used when generic [send] is invoked by shared conformance harnesses. */
    public fun setDefaultConformanceTag(tag: String) {
        defaultSendTag = tag
    }

    override fun maxPayloadBytes(): Int = profile.maxFrameBytes

    override fun estimatedCost(): TransportCost =
        TransportCost(
            latencyClass = if (profile.allowBridging) LatencyClass.MEDIUM else LatencyClass.SLOW,
            batteryImpact = ImpactLevel.MEDIUM,
            privacyExposure = PrivacyExposure.INTERNET_METADATA,
            metered = true,
            isOneWay = false,
        )

    override suspend fun configure(config: NostrSubscriptionConfig) {
        mutex.withLock {
            this.config = config
            if (config.mode == InternetMode.OFF) {
                closeAllSocketsLocked(reason = TransportUnavailabilityReason.INTERNET_DISABLED)
                return
            }
            if (_state.value == TransportState.RUNNING) {
                reconnectRelaysLocked()
            }
        }
    }

    override suspend fun start() {
        mutex.withLock {
            if (config.mode == InternetMode.OFF) {
                _state.value = TransportState.STOPPED
                _isAvailable.value = false
                _unavailabilityReason.value = TransportUnavailabilityReason.INTERNET_DISABLED
                return
            }
            if (_state.value == TransportState.RUNNING) return
            _state.value = TransportState.STARTING
            _state.value = TransportState.RUNNING
            reconnectRelaysLocked()
            refreshAvailabilityLocked()
        }
    }

    override suspend fun stop() {
        mutex.withLock {
            if (_state.value == TransportState.STOPPED && activeSockets.isEmpty()) return
            _state.value = TransportState.STOPPING
            closeAllSocketsLocked(
                reason =
                    if (config.mode == InternetMode.OFF) {
                        TransportUnavailabilityReason.INTERNET_DISABLED
                    } else {
                        TransportUnavailabilityReason.STOPPED
                    },
            )
            _state.value = TransportState.STOPPED
        }
    }

    override suspend fun send(
        frame: ByteArray,
        peer: PeerId?,
    ): SendResult {
        if (config.mode == InternetMode.OFF || _state.value != TransportState.RUNNING) {
            return SendResult.Unavailable
        }
        val expirySec = (clock.nowWallMs() + ProtocolConstants.DEFAULT_EXPIRY_MS) / 1000L
        val targetTag = config.ownMailboxTags.firstOrNull() ?: defaultSendTag
        return publishInternal(frame, targetTag, expirySec, peer)
    }

    override suspend fun sendAddressed(
        frame: ByteArray,
        recipientMailboxTag: String,
        relayExpirySec: Long,
    ): SendResult {
        if (config.mode == InternetMode.OFF || _state.value != TransportState.RUNNING) {
            return SendResult.Unavailable
        }
        return publishInternal(frame, recipientMailboxTag, relayExpirySec, targetPeer = null)
    }

    override suspend fun sendBridged(
        frame: ByteArray,
        relayExpirySec: Long,
    ): SendResult =
        if (config.mode != InternetMode.BRIDGE || _state.value != TransportState.RUNNING || !profile.allowBridging) {
            SendResult.Unavailable
        } else {
            publishInternal(frame, NostrEventCodec.BRIDGE_ROUTING_TAG, relayExpirySec, targetPeer = null)
        }

    private suspend fun publishInternal(
        frame: ByteArray,
        routingTag: String,
        relayExpirySec: Long,
        targetPeer: PeerId?,
    ): SendResult =
        when {
            frame.isEmpty() || frame.size > maxPayloadBytes() ->
                SendResult.PermanentFailure("Frame size ${frame.size} outside 1..${maxPayloadBytes()}")

            config.mode == InternetMode.OFF || _state.value != TransportState.RUNNING ->
                SendResult.Unavailable

            else -> {
                val sockets = selectTargetSockets(targetPeer)
                when {
                    sockets == null -> SendResult.Unavailable
                    sockets.isEmpty() -> SendResult.TransientFailure("No connected Nostr relays")
                    else -> sendSignedEventToSockets(sockets, frame, routingTag, relayExpirySec)
                }
            }
        }

    private suspend fun selectTargetSockets(targetPeer: PeerId?): List<WebSocket>? =
        mutex.withLock {
            when {
                config.mode == InternetMode.OFF || _state.value != TransportState.RUNNING -> null
                targetPeer != null -> activeSockets[targetPeer.value]?.let { listOf(it) } ?: emptyList()
                else -> activeSockets.values.toList()
            }
        }

    private fun sendSignedEventToSockets(
        sockets: List<WebSocket>,
        frame: ByteArray,
        routingTag: String,
        relayExpirySec: Long,
    ): SendResult {
        val event =
            codec.wrapAndSignFrame(
                wireFrame = frame,
                routingTagValue = routingTag,
                relayExpirySec = relayExpirySec,
                nowWallSec = clock.nowWallMs() / 1000L,
            )
        val payload = codec.encodeEventPublishMessage(event)
        val sentCount = sockets.count { it.send(payload) }
        return if (sentCount > 0) {
            SendResult.Sent
        } else {
            SendResult.TransientFailure("Relay WebSocket send returned false")
        }
    }

    private fun reconnectRelaysLocked() {
        val validRelays =
            config.relayUrls
                .map { it.trim() }
                .filter { it.startsWith("wss://") || (allowCleartextWsForTests && it.startsWith("ws://")) }
                .toSet()

        // Close removed relays immediately
        for ((url, ws) in activeSockets.entries.toList()) {
            if (url !in validRelays) {
                activeGenerations.remove(url)
                activeSockets.remove(url)
                connectedRelays.remove(url)
                ws.send(codec.encodeCloseMessage(SUB_OWN))
                ws.send(codec.encodeCloseMessage(SUB_BRIDGE))
                ws.close(1000, "Relay removed")
                ws.cancel()
            }
        }

        // Connect new relays
        for (url in validRelays) {
            if (!activeSockets.containsKey(url)) {
                val gen = socketGeneration.incrementAndGet()
                activeGenerations[url] = gen
                val request = Request.Builder().url(relayUrlRewriterForTests(url)).build()
                val ws = httpClient.newWebSocket(request, RelayListener(url, gen))
                activeSockets[url] = ws
            }
        }
        resubscribeAllLocked()
        refreshAvailabilityLocked()
    }

    private fun resubscribeAllLocked() {
        val nowSec = clock.nowWallMs() / 1000L
        val ownTags = config.ownMailboxTags
        val enableBridgeSub = config.mode == InternetMode.BRIDGE && profile.allowBridging

        for (ws in activeSockets.values) {
            if (ownTags.isNotEmpty()) {
                ws.send(codec.encodeReqMessage(SUB_OWN, ownTags, sinceEpochSec = maxOf(0L, nowSec - 86_400L)))
            } else {
                ws.send(codec.encodeCloseMessage(SUB_OWN))
            }
            if (enableBridgeSub) {
                ws.send(
                    codec.encodeReqMessage(
                        SUB_BRIDGE,
                        setOf(NostrEventCodec.BRIDGE_ROUTING_TAG),
                        sinceEpochSec = maxOf(0L, nowSec - 3_600L),
                    ),
                )
            } else {
                ws.send(codec.encodeCloseMessage(SUB_BRIDGE))
            }
        }
    }

    private fun closeAllSocketsLocked(reason: TransportUnavailabilityReason) {
        for ((url, ws) in activeSockets.entries.toList()) {
            activeGenerations.remove(url)
            activeSockets.remove(url)
            connectedRelays.remove(url)
            runCatching {
                ws.send(codec.encodeCloseMessage(SUB_OWN))
                ws.send(codec.encodeCloseMessage(SUB_BRIDGE))
                ws.close(1000, "Internet Mode OFF")
                ws.cancel()
            }
        }
        _connectedPeers.value = emptySet()
        _isAvailable.value = false
        _unavailabilityReason.value = reason
    }

    private fun refreshAvailabilityLocked() {
        val peers = connectedRelays.map { PeerId(it) }.toSet()
        _connectedPeers.value = peers
        val available = _state.value == TransportState.RUNNING && config.mode != InternetMode.OFF && peers.isNotEmpty()
        _isAvailable.value = available
        _unavailabilityReason.value =
            when {
                config.mode == InternetMode.OFF -> TransportUnavailabilityReason.INTERNET_DISABLED
                _state.value != TransportState.RUNNING -> TransportUnavailabilityReason.STOPPED
                peers.isEmpty() -> TransportUnavailabilityReason.NO_NETWORK
                else -> TransportUnavailabilityReason.NONE
            }
    }

    private fun buildClient(linkProfile: NostrLinkProfile): OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(linkProfile.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(linkProfile.publishTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

    private inner class RelayListener(
        private val relayUrl: String,
        private val generation: Long,
    ) : WebSocketListener() {
        override fun onOpen(
            webSocket: WebSocket,
            response: Response,
        ) {
            if (activeGenerations[relayUrl] != generation ||
                _state.value != TransportState.RUNNING ||
                config.mode == InternetMode.OFF
            ) {
                webSocket.close(1000, "Already stopped")
                webSocket.cancel()
                return
            }
            connectedRelays.add(relayUrl)
            val nowSec = clock.nowWallMs() / 1000L
            if (config.ownMailboxTags.isNotEmpty()) {
                webSocket.send(codec.encodeReqMessage(SUB_OWN, config.ownMailboxTags, maxOf(0L, nowSec - 86_400L)))
            }
            if (config.mode == InternetMode.BRIDGE && profile.allowBridging) {
                webSocket.send(
                    codec.encodeReqMessage(
                        SUB_BRIDGE,
                        setOf(NostrEventCodec.BRIDGE_ROUTING_TAG),
                        maxOf(
                            0L,
                            nowSec - 3_600L,
                        ),
                    ),
                )
            }
            refreshAvailabilityLocked()
        }

        override fun onMessage(
            webSocket: WebSocket,
            text: String,
        ) {
            if (activeGenerations[relayUrl] != generation ||
                _state.value != TransportState.RUNNING ||
                config.mode == InternetMode.OFF
            ) {
                return
            }
            val frameBytes = extractInboundFrame(text) ?: return
            _inboundFrames.tryEmit(
                InboundFrame(
                    transportId = TransportId.INTERNET_NOSTR,
                    bytes = frameBytes,
                    fromPeer = PeerId(relayUrl),
                    receivedAtMonotonicMs = clock.nowMonotonicMs(),
                    receivedAtWallMs = clock.nowWallMs(),
                ),
            )
        }

        private fun extractInboundFrame(text: String): ByteArray? {
            val arr = codec.parseRelayMessage(text)
            val isEvent = arr != null && arr.size >= 3 && arr[0].jsonPrimitive.content == "EVENT"
            val eventObj = if (isEvent) runCatching { arr[2].jsonObject }.getOrNull() else null
            return eventObj?.let { codec.verifyAndExtractFrame(it, maxPayloadBytes()) }
        }

        override fun onClosed(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) {
            if (activeGenerations.remove(relayUrl, generation)) {
                activeSockets.remove(relayUrl, webSocket)
                connectedRelays.remove(relayUrl)
                refreshAvailabilityLocked()
            }
        }

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?,
        ) {
            if (activeGenerations.remove(relayUrl, generation)) {
                activeSockets.remove(relayUrl, webSocket)
                connectedRelays.remove(relayUrl)
                refreshAvailabilityLocked()
            }
        }
    }

    private companion object {
        const val SUB_OWN = "om-own"
        const val SUB_BRIDGE = "om-bridge"
    }
}
