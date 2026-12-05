package com.omnimesh.app

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.omnimesh.app.data.db.OmniMeshDatabase
import com.omnimesh.app.data.keystore.KeyWrappingCipher
import com.omnimesh.core.publicmode.AmateurRadioPublicCodec
import com.omnimesh.core.publicmode.EncryptedPayloadForbiddenInPublicModeException
import com.omnimesh.core.service.DeliveryState
import com.omnimesh.core.service.DisclosureType
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.ServiceError
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.service.WipeState
import com.omnimesh.core.store.InMemoryKeyStore
import com.omnimesh.transport.ble.BleRadioBridge
import com.omnimesh.transport.ble.BleRadioEventListener
import com.omnimesh.transport.ble.BleRadioStartResult
import com.omnimesh.transport.nostr.NostrTransport
import com.omnimesh.transport.qr.AnimatedQrTransferController
import com.omnimesh.transport.radio.AcousticRadioModem
import com.omnimesh.transport.radio.PublicRadioFrame
import com.omnimesh.transport.radio.RadioPublicAudioAdapter
import com.omnimesh.transport.radio.RadioTransmitResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class TestWrappingCipher(
    private val auditEvents: MutableList<String> = mutableListOf(),
) : KeyWrappingCipher {
    private var key: SecretKey? = null

    private fun ensureKey(): SecretKey =
        key ?: KeyGenerator
            .getInstance("AES")
            .apply { init(256) }
            .generateKey()
            .also { key = it }

    override fun wrap(
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, ensureKey(), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return byteArrayOf(0x01) + iv + cipher.doFinal(plaintext)
    }

    override fun unwrap(
        blob: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val active = key ?: error("Master key destroyed")
        val iv = blob.copyOfRange(1, 13)
        val ct = blob.copyOfRange(13, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, active, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ct)
    }

    override fun hasMasterKey(): Boolean = key != null

    override fun deleteMasterKey() {
        auditEvents.add("DELETE_KEYSTORE_KEY")
        key = null
    }
}

private class VirtualBleMeshFabric(
    private val edges: Set<Pair<String, String>>,
    private val mtu: Int = 247,
) {
    private val listeners = ConcurrentHashMap<String, BleRadioEventListener>()

    @Volatile
    var partitionBlocked: Boolean = false

    fun bridgeFor(nodeId: String): BleRadioBridge =
        object : BleRadioBridge {
            override fun startRadio(
                ephemeralAdvertisingId: ByteArray,
                listener: BleRadioEventListener,
            ): BleRadioStartResult {
                listeners[nodeId] = listener
                if (!partitionBlocked) {
                    connectNeighbors(nodeId)
                }
                return BleRadioStartResult.Started
            }

            override fun stopRadio() {
                listeners.remove(nodeId)
                for ((otherId, otherListener) in listeners) {
                    if (areAdjacent(nodeId, otherId)) {
                        otherListener.onPeerDisconnected(nodeId)
                    }
                }
            }

            override suspend fun writeChunk(
                peerToken: String,
                chunkBytes: ByteArray,
            ): Boolean {
                val allowed = !partitionBlocked && areAdjacent(nodeId, peerToken)
                val target = if (allowed) listeners[peerToken] else null
                if (target != null) {
                    target.onChunkReceived(nodeId, chunkBytes.copyOf())
                }
                return target != null
            }
        }

    fun setPartition(blocked: Boolean) {
        partitionBlocked = blocked
        for ((idA, listenerA) in listeners) {
            for ((idB, _) in listeners) {
                if (idA != idB && areAdjacent(idA, idB)) {
                    if (blocked) {
                        listenerA.onPeerDisconnected(idB)
                    } else {
                        listenerA.onPeerConnected(idB, mtu)
                    }
                }
            }
        }
    }

    private fun connectNeighbors(nodeId: String) {
        val selfListener = listeners[nodeId] ?: return
        for ((otherId, otherListener) in listeners) {
            if (otherId != nodeId && areAdjacent(nodeId, otherId)) {
                selfListener.onPeerConnected(otherId, mtu)
                otherListener.onPeerConnected(nodeId, mtu)
            }
        }
    }

    private fun areAdjacent(
        a: String,
        b: String,
    ): Boolean = (a to b) in edges || (b to a) in edges
}

private class TestNostrRelayServer {
    private val server = MockWebServer()
    val openSockets = AtomicInteger(0)
    private val subsBySocket = ConcurrentHashMap<WebSocket, MutableMap<String, Set<String>>>()

    fun start(): String {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response,
                            ) {
                                openSockets.incrementAndGet()
                                subsBySocket[webSocket] = ConcurrentHashMap()
                            }

                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String,
                            ) {
                                handleMessage(webSocket, text)
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                if (subsBySocket.remove(webSocket) != null) openSockets.decrementAndGet()
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                if (subsBySocket.remove(webSocket) != null) openSockets.decrementAndGet()
                            }
                        },
                    )
            }
        server.start()
        return server.url("/").toString().replaceFirst("http://", "ws://")
    }

    fun shutdown() {
        server.shutdown()
    }

    private fun handleMessage(
        socket: WebSocket,
        text: String,
    ) {
        val arr = runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull() ?: return
        if (arr.isEmpty()) return
        when (arr[0].jsonPrimitive.content) {
            "REQ" ->
                if (arr.size >= 3) {
                    val tags =
                        arr[2]
                            .jsonObject["#t"]
                            ?.jsonArray
                            ?.map { it.jsonPrimitive.content }
                            ?.toSet()
                            .orEmpty()
                    subsBySocket[socket]?.put(arr[1].jsonPrimitive.content, tags)
                }

            "CLOSE" -> if (arr.size >= 2) subsBySocket[socket]?.remove(arr[1].jsonPrimitive.content)
            "EVENT" -> if (arr.size >= 2) broadcast(socket, arr[1].jsonObject)
        }
    }

    private fun broadcast(
        sender: WebSocket,
        event: JsonObject,
    ) {
        val eventTags =
            event["tags"]
                ?.jsonArray
                ?.filter { it.jsonArray.size >= 2 && it.jsonArray[0].jsonPrimitive.content == "t" }
                ?.map { it.jsonArray[1].jsonPrimitive.content }
                ?.toSet()
                .orEmpty()
        for ((peerWs, subs) in subsBySocket) {
            val sub =
                if (peerWs != sender) {
                    subs.entries.firstOrNull { (_, wanted) -> wanted.any { it in eventTags } }
                } else {
                    null
                }
            if (sub != null) {
                val payload =
                    buildJsonArray {
                        add(JsonPrimitive("EVENT"))
                        add(JsonPrimitive(sub.key))
                        add(event)
                    }.toString()
                peerWs.send(payload)
            }
        }
    }
}

/**
 * Full-stack Android integration tests proving Person B's [AndroidOmniMeshService],
 * [com.omnimesh.transport.ble.BleMeshTransport], and Phase 2/6/7 adapters wired directly
 * to Person A's real `CoreMessagingService`, `RoomStores`, `AndroidKeyStoreManager`,
 * `AndroidPanicWipeCoordinator`, `NostrTransport`, `LtFountainCodec`, and `AmateurRadioPublicCodec`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RealAppIntegrationTest {
    private fun createNode(
        context: Context,
        rootDir: File,
        dbName: String,
        bleBridge: BleRadioBridge,
        wrappingCipher: KeyWrappingCipher = TestWrappingCipher(),
        onDbClosed: () -> Unit = {},
        displayName: String = "Node",
        wsRelayUrl: String? = null,
    ): AndroidOmniMeshService {
        val keysDir = File(rootDir, "keys")
        val cacheDir = File(rootDir, "cache").apply { mkdirs() }
        val dbFile = context.getDatabasePath(dbName)
        val deps =
            AndroidRuntimeDependencies(
                appContext = context,
                cryptoFactory = { TestJcaCryptoBackend() },
                wrappingCipherFactory = { wrappingCipher },
                bleRadioBridgeFactory = { bleBridge },
                nostrTransportFactory = {
                    NostrTransport(
                        allowCleartextWsForTests = true,
                        relayUrlRewriterForTests = { url -> wsRelayUrl ?: url },
                    )
                },
                databaseOpener = { ctx, _ ->
                    Room
                        .databaseBuilder(ctx, OmniMeshDatabase::class.java, dbName)
                        .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                        .allowMainThreadQueries()
                        .build()
                },
                noBackupDirProvider = { rootDir },
                keysDirProvider = { keysDir },
                databaseFileProvider = { dbFile },
                cacheDirProvider = { cacheDir },
                onDatabaseClosed = onDbClosed,
                initialDisplayName = displayName,
            )
        return AndroidOmniMeshService(deps)
    }

    @Test
    fun `three-node offline BLE relay A to B to C with real Room stores delivers message and signed receipt`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val fabric = VirtualBleMeshFabric(edges = setOf("A" to "B", "B" to "C"), mtu = 247)
            val rootA = File(ctx.cacheDir, "nodeA_$runId").apply { mkdirs() }
            val rootB = File(ctx.cacheDir, "nodeB_$runId").apply { mkdirs() }
            val rootC = File(ctx.cacheDir, "nodeC_$runId").apply { mkdirs() }
            val nodeA = createNode(ctx, rootA, "a_$runId.db", fabric.bridgeFor("A"), displayName = "Alice")
            val nodeB = createNode(ctx, rootB, "b_$runId.db", fabric.bridgeFor("B"), displayName = "RelayBob")
            val nodeC = createNode(ctx, rootC, "c_$runId.db", fabric.bridgeFor("C"), displayName = "Carol")
            try {
                assertTrue(nodeA.start() is ServiceResult.Success)
                assertTrue(nodeB.start() is ServiceResult.Success)
                assertTrue(nodeC.start() is ServiceResult.Success)

                val idA = requireNotNull(nodeA.localIdentity.value)
                val idC = requireNotNull(nodeC.localIdentity.value)
                val carolOnA = (nodeA.importContactCard(idC.contactCardPayload) as ServiceResult.Success).value
                val aliceOnC = (nodeC.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value
                assertTrue(nodeA.markContactVerified(carolOnA.id, idC.fingerprint) is ServiceResult.Success)
                assertTrue(nodeC.markContactVerified(aliceOnC.id, idA.fingerprint) is ServiceResult.Success)

                // Send encrypted message from A to C with Internet OFF; B relays opaquely via RoomQueueStore!
                assertTrue(
                    nodeA.sendMessage(carolOnA.id, "Hello Carol across Room+BLE relay!") is ServiceResult.Success,
                )

                // Carol receives & decrypts the message
                withTimeout(5_000L) {
                    while (nodeC.observeMessages(aliceOnC.id).first().none { it.body.contains("Room+BLE") }) {
                        delay(30)
                    }
                }
                // Relay B has zero plaintext chats (opaque third-party relay)
                assertTrue(nodeB.conversations.value.isEmpty())

                // Alice receives Carol's signed encrypted delivery receipt back across B!
                withTimeout(5_000L) {
                    while (
                        nodeA.observeMessages(carolOnA.id).first().none {
                            it.deliveryState is DeliveryState.Delivered
                        }
                    ) {
                        delay(30)
                    }
                }
            } finally {
                nodeA.shutdownAndCloseDatabase()
                nodeB.shutdownAndCloseDatabase()
                nodeC.shutdownAndCloseDatabase()
                listOf("a_$runId.db", "b_$runId.db", "c_$runId.db").forEach { ctx.deleteDatabase(it) }
                listOf(rootA, rootB, rootC).forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `save-before-send survives cold restart then key-first panic wipe destroys keys before DB and starts fresh`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val fabric = VirtualBleMeshFabric(edges = setOf("A" to "C"), mtu = 517).apply { partitionBlocked = true }
            val auditEvents = mutableListOf<String>()
            val sharedCipherA = TestWrappingCipher(auditEvents)
            val rootA = File(ctx.cacheDir, "wipeA_$runId").apply { mkdirs() }
            val rootC = File(ctx.cacheDir, "wipeC_$runId").apply { mkdirs() }
            val dbNameA = "wipe_a_$runId.db"
            val dbNameC = "wipe_c_$runId.db"

            var nodeA =
                createNode(
                    ctx,
                    rootA,
                    dbNameA,
                    fabric.bridgeFor("A"),
                    wrappingCipher = sharedCipherA,
                    onDbClosed = { auditEvents.add("CLOSE_DATABASE") },
                    displayName = "Alice",
                )
            val nodeC = createNode(ctx, rootC, dbNameC, fabric.bridgeFor("C"), displayName = "Carol")
            try {
                nodeA.start()
                nodeC.start()
                val originalFingerprint = requireNotNull(nodeA.localIdentity.value).fingerprint
                val idC = requireNotNull(nodeC.localIdentity.value)
                val carolOnA = (nodeA.importContactCard(idC.contactCardPayload) as ServiceResult.Success).value
                nodeC.importContactCard(requireNotNull(nodeA.localIdentity.value).contactCardPayload)

                // Queue while offline (BLE partitioned, Internet OFF) -> WaitingInternetOff
                val queued =
                    (
                        nodeA.sendMessage(
                            carolOnA.id,
                            "Persisted before cold restart",
                        ) as ServiceResult.Success
                    ).value
                assertEquals(DeliveryState.WaitingInternetOff, queued.deliveryState)

                // Simulate full process kill & cold restart on SAME Room DB + Keystore wrapping key
                nodeA.shutdownAndCloseDatabase()
                auditEvents.clear()
                nodeA =
                    createNode(
                        ctx,
                        rootA,
                        dbNameA,
                        fabric.bridgeFor("A"),
                        wrappingCipher = sharedCipherA,
                        onDbClosed = { auditEvents.add("CLOSE_DATABASE") },
                        displayName = "Alice",
                    )
                nodeA.start()
                assertEquals(originalFingerprint, nodeA.localIdentity.value?.fingerprint)
                assertEquals(1, nodeA.observeMessages(carolOnA.id).first().size)

                // Reconnect BLE -> queued message flushes and delivers automatically
                fabric.setPartition(false)
                withTimeout(5_000L) {
                    while (
                        nodeA.observeMessages(carolOnA.id).first().none {
                            it.deliveryState is DeliveryState.Delivered
                        }
                    ) {
                        delay(30)
                    }
                }

                // Trigger key-first panic wipe
                assertTrue(nodeA.requestPanicWipe() is ServiceResult.Success)
                assertEquals(WipeState.Completed, nodeA.wipeState.value)
                assertNull(nodeA.localIdentity.value)
                assertFalse(sharedCipherA.hasMasterKey())
                assertEquals(listOf("DELETE_KEYSTORE_KEY", "CLOSE_DATABASE"), auditEvents)
                assertFalse(ctx.getDatabasePath(dbNameA).exists())

                // "Start Fresh" cleanly opens a new database with a brand-new cryptographic identity
                assertTrue(nodeA.start() is ServiceResult.Success)
                assertEquals(WipeState.Idle, nodeA.wipeState.value)
                val freshFingerprint = requireNotNull(nodeA.localIdentity.value).fingerprint
                assertNotEquals(originalFingerprint, freshFingerprint)
                assertTrue(nodeA.contacts.value.isEmpty())
            } finally {
                nodeA.shutdownAndCloseDatabase()
                nodeC.shutdownAndCloseDatabase()
                listOf(dbNameA, dbNameC).forEach { ctx.deleteDatabase(it) }
                listOf(rootA, rootC).forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `internet disclosures satellite slow-link and opt-out preserving BLE work end-to-end`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val relay = TestNostrRelayServer()
            val wsUrl = relay.start()
            val fabric = VirtualBleMeshFabric(edges = setOf("A" to "C"), mtu = 517).apply { partitionBlocked = true }
            val rootA = File(ctx.cacheDir, "netA_$runId").apply { mkdirs() }
            val rootC = File(ctx.cacheDir, "netC_$runId").apply { mkdirs() }
            val nodeA =
                createNode(
                    ctx,
                    rootA,
                    "net_a_$runId.db",
                    fabric.bridgeFor("A"),
                    displayName = "Alice",
                    wsRelayUrl = wsUrl,
                )
            val nodeC = createNode(ctx, rootC, "net_c_$runId.db", fabric.bridgeFor("C"), displayName = "Carol")
            try {
                nodeA.start()
                nodeC.start()
                val idA = requireNotNull(nodeA.localIdentity.value)
                val idC = requireNotNull(nodeC.localIdentity.value)
                val carolOnA = (nodeA.importContactCard(idC.contactCardPayload) as ServiceResult.Success).value
                val aliceOnC = (nodeC.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value

                // First-use and Bridge disclosures are strictly enforced
                val firstErr = nodeA.setInternetMode(InternetMode.OWN_MESSAGES) as ServiceResult.Failure
                assertEquals(ServiceError.DisclosureRequired(DisclosureType.INTERNET_FIRST_USE), firstErr.error)
                val bridgeErr =
                    nodeA.setInternetMode(
                        InternetMode.BRIDGE,
                        acknowledgedFirstUseDisclosure = true,
                    ) as ServiceResult.Failure
                assertEquals(ServiceError.DisclosureRequired(DisclosureType.BRIDGE_OPT_IN), bridgeErr.error)

                // Validate the public wss:// API while the test transport directs the connection to MockWebServer.
                assertTrue(nodeA.updateNostrRelays(listOf("http://insecure.example")) is ServiceResult.Failure)
                assertTrue(nodeA.updateNostrRelays(listOf("wss://relay.example.org")) is ServiceResult.Success)

                // Verify Satellite slow-link bridge drops NostrTransport maxPayloadBytes to 408B
                // (fits minimum encrypted v1 chat + receipt frames while blocking 480B multi-fragment frames)
                val nostr = requireNotNull(nodeA.activeNostrTransportOrNull)
                nodeA.setSatelliteSlowLink(true)
                assertEquals(408, nostr.maxPayloadBytes())
                nodeA.setSatelliteSlowLink(false)
                assertEquals(480, nostr.maxPayloadBytes())

                // Wait for the app's consent observer and the actual connection before testing opt-out.
                assertTrue(
                    nodeA.setInternetMode(InternetMode.OWN_MESSAGES, acknowledgedFirstUseDisclosure = true)
                        is ServiceResult.Success,
                )
                withTimeout(5_000L) {
                    nodeA.internetConsent.first { it.mode == InternetMode.OWN_MESSAGES }
                    nostr.isAvailable.first { it }
                    while (relay.openSockets.get() == 0) {
                        delay(20)
                    }
                }
                assertTrue(nodeA.disableInternetImmediately() is ServiceResult.Success)
                assertFalse(nostr.isAvailable.value)
                withTimeout(5_000L) {
                    nodeA.internetConsent.first { it.mode == InternetMode.OFF && !it.isShuttingDown }
                    while (relay.openSockets.get() != 0) {
                        delay(20)
                    }
                }

                // Reconnect BLE after Internet opt-out -> offline delivery still succeeds
                fabric.setPartition(false)
                assertTrue(
                    nodeA.sendMessage(carolOnA.id, "Delivered offline after Internet OFF") is ServiceResult.Success,
                )
                withTimeout(5_000L) {
                    while (nodeC.observeMessages(aliceOnC.id).first().none { it.body.contains("Internet OFF") }) {
                        delay(30)
                    }
                }
            } finally {
                nodeA.shutdownAndCloseDatabase()
                nodeC.shutdownAndCloseDatabase()
                relay.shutdown()
                listOf("net_a_$runId.db", "net_c_$runId.db").forEach { ctx.deleteDatabase(it) }
                listOf(rootA, rootC).forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `Phase 2 LT fountain QR bridge and Phase 6 amateur radio codec enforce invariants`() =
        runBlocking {
            val crypto = TestJcaCryptoBackend()

            // Phase 2: encode 2 KB payload via LtFountainEncoder -> drop ~33% frames -> reconstruct via QR
            val payload = ByteArray(2_048) { (it * 31 + 7).toByte() }
            val frames =
                AnimatedQrTransferController.encodePayloadToQrFrames(
                    crypto = crypto,
                    payloadBytes = payload,
                    blockSize = 320,
                    repairFrameCount = 16,
                )
            val qrController =
                AnimatedQrTransferController(AnimatedQrTransferController.coreFountainDecoderBridge(crypto))
            val survivingFrames = frames.filterIndexed { index, _ -> index % 3 != 1 }
            val decoded =
                survivingFrames.firstNotNullOfOrNull { frame ->
                    qrController.onScannedQrText(frame.encodeToQrText())
                }
            assertNotNull("Expected LT fountain QR reconstruction under 33% frame loss", decoded)
            assertArrayEquals(payload, decoded)
            assertTrue(qrController.progress.value.isComplete)

            // Phase 6: AmateurRadioPublicCodec signed 0x80 plaintext succeeds; encrypted v1 is rejected
            val keyStore = InMemoryKeyStore(crypto)
            val radioAdapter =
                RadioPublicAudioAdapter(
                    object : AcousticRadioModem {
                        override suspend fun modulatePublicFrame(bytes: ByteArray): Boolean = true
                    },
                )
            assertTrue(radioAdapter.enableLicensedTransmit("VU2OMN", confirmedAmateurLicence = true))

            val signedPublicBytes =
                AmateurRadioPublicCodec.createAndSign(
                    crypto = crypto,
                    keyStore = keyStore,
                    callsign = "VU2OMN",
                    plaintext = "CQ CQ DE VU2OMN EMERGENCY BEACON",
                    createdAtMs = 1_795_694_400_000L,
                )
            val txOk =
                radioAdapter.transmitPublicSigned(
                    PublicRadioFrame(
                        msgTypeByte = RadioPublicAudioAdapter.PUBLIC_SIGNED_MSG_TYPE,
                        isEncryptedPayload = false,
                        callsign = "VU2OMN",
                        signedPlaintextBytes = signedPublicBytes,
                    ),
                )
            assertEquals(RadioTransmitResult.TransmittedPublicSigned, txOk)
            val verified = radioAdapter.decodeAndVerifyInbound(crypto, signedPublicBytes).getOrThrow()
            assertEquals("VU2OMN", verified.callsign)
            assertEquals("CQ CQ DE VU2OMN EMERGENCY BEACON", verified.plaintext)

            // Encrypted v1 DIRECT_MESSAGE wire header (version=1, headerLen=32, msgType=1) MUST be rejected!
            val encryptedV1Frame =
                ByteArray(64).apply {
                    this[0] = 0x01
                    this[1] = 0x20
                    this[2] = 0x01
                }
            val txBlocked =
                radioAdapter.transmitPublicSigned(
                    PublicRadioFrame(
                        msgTypeByte = RadioPublicAudioAdapter.PUBLIC_SIGNED_MSG_TYPE,
                        isEncryptedPayload = false,
                        callsign = "VU2OMN",
                        signedPlaintextBytes = encryptedV1Frame,
                    ),
                )
            assertTrue(txBlocked is RadioTransmitResult.Rejected)
            val rxResult = radioAdapter.decodeAndVerifyInbound(crypto, encryptedV1Frame)
            assertTrue(rxResult.exceptionOrNull() is EncryptedPayloadForbiddenInPublicModeException)
        }
}
