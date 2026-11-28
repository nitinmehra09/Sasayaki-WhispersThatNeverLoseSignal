package com.omnimesh.app

import android.content.Context
import android.content.Intent
import android.nfc.NfcAdapter
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.omnimesh.app.data.db.OmniMeshDatabase
import com.omnimesh.app.data.keystore.KeyWrappingCipher
import com.omnimesh.app.nfc.AndroidNfcContactReader
import com.omnimesh.core.nfc.NfcContactPayloadCodec
import com.omnimesh.core.service.DeliveryState
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.transport.SendResult
import com.omnimesh.core.transport.TransportId
import com.omnimesh.transport.ble.BleRadioBridge
import com.omnimesh.transport.ble.BleRadioEventListener
import com.omnimesh.transport.ble.BleRadioStartResult
import com.omnimesh.transport.nfc.NfcContactExchangeAdapter
import com.omnimesh.transport.nfc.NfcContactResult
import com.omnimesh.transport.nostr.NostrLinkProfile
import com.omnimesh.transport.nostr.NostrTransport
import com.omnimesh.transport.qr.AnimatedQrTransferController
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class IsolatedAesWrappingCipher : KeyWrappingCipher {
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
        key = null
    }
}

private object DisabledBleBridge : BleRadioBridge {
    override fun startRadio(
        ephemeralAdvertisingId: ByteArray,
        listener: BleRadioEventListener,
    ): BleRadioStartResult = BleRadioStartResult.RadioDisabled

    override fun stopRadio() = Unit

    override suspend fun writeChunk(
        peerToken: String,
        chunkBytes: ByteArray,
    ): Boolean = false
}

private class IsolatedMockRelay {
    private val server = MockWebServer()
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
                                subsBySocket[webSocket] = ConcurrentHashMap()
                            }

                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String,
                            ) {
                                handle(webSocket, text)
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                subsBySocket.remove(webSocket)
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                subsBySocket.remove(webSocket)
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

    private fun handle(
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
            if (peerWs == sender) continue
            val sub = subs.entries.firstOrNull { (_, wanted) -> wanted.any { it in eventTags } }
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
 * Isolated end-to-end tests proving each later-phase transport delivers real encrypted OmniMesh
 * messages into chat with BLE disabled so no other transport can hide a failure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase2To7TransportsIntegrationTest {
    private fun createIsolatedNode(
        context: Context,
        rootDir: File,
        dbName: String,
        wsRelayUrl: String?,
        displayName: String,
    ): AndroidOmniMeshService {
        val deps =
            AndroidRuntimeDependencies(
                appContext = context,
                cryptoFactory = { TestJcaCryptoBackend() },
                wrappingCipherFactory = { IsolatedAesWrappingCipher() },
                bleRadioBridgeFactory = { DisabledBleBridge },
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
                keysDirProvider = { File(rootDir, "keys") },
                databaseFileProvider = { context.getDatabasePath(dbName) },
                cacheDirProvider = { File(rootDir, "cache").apply { mkdirs() } },
                initialDisplayName = displayName,
            )
        return AndroidOmniMeshService(deps)
    }

    @Test
    fun `Gap 1 Satellite Slow-Link delivers short message and receipt with BLE off and bridge paused`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val relay = IsolatedMockRelay()
            val wsUrl = relay.start()
            val rootA = File(ctx.cacheDir, "satA_$runId").apply { mkdirs() }
            val rootB = File(ctx.cacheDir, "satB_$runId").apply { mkdirs() }
            val nodeA = createIsolatedNode(ctx, rootA, "sat_a_$runId.db", wsUrl, "Alice")
            val nodeB = createIsolatedNode(ctx, rootB, "sat_b_$runId.db", wsUrl, "Bob")
            try {
                assertTrue(nodeA.start() is ServiceResult.Success)
                assertTrue(nodeB.start() is ServiceResult.Success)

                // BLE is disabled on both nodes; enable Satellite Slow-Link before enabling Internet Mode
                nodeA.setSatelliteSlowLink(true)
                nodeB.setSatelliteSlowLink(true)
                assertEquals(
                    NostrLinkProfile.SATELLITE_SLOW_LINK_MAX_FRAME_BYTES,
                    nodeA.activeNostrTransportOrNull?.maxPayloadBytes(),
                )

                val idA = requireNotNull(nodeA.localIdentity.value)
                val idB = requireNotNull(nodeB.localIdentity.value)
                val bobOnA = (nodeA.importContactCard(idB.contactCardPayload) as ServiceResult.Success).value
                val aliceOnB = (nodeB.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value
                assertTrue(nodeA.markContactVerified(bobOnA.id, idB.fingerprint) is ServiceResult.Success)
                assertTrue(nodeB.markContactVerified(aliceOnB.id, idA.fingerprint) is ServiceResult.Success)

                assertTrue(nodeA.updateNostrRelays(listOf("wss://relay.local.test")) is ServiceResult.Success)
                assertTrue(nodeB.updateNostrRelays(listOf("wss://relay.local.test")) is ServiceResult.Success)
                assertTrue(
                    nodeA.setInternetMode(
                        InternetMode.BRIDGE,
                        acknowledgedFirstUseDisclosure = true,
                        acknowledgedBridgeDisclosure = true,
                    ) is ServiceResult.Success,
                )
                assertTrue(
                    nodeB.setInternetMode(
                        InternetMode.OWN_MESSAGES,
                        acknowledgedFirstUseDisclosure = true,
                    ) is ServiceResult.Success,
                )

                withTimeout(5_000L) {
                    while (
                        nodeA.activeNostrTransportOrNull?.isAvailable?.value != true ||
                        nodeB.activeNostrTransportOrNull?.isAvailable?.value != true
                    ) {
                        delay(20)
                    }
                }
                delay(80)

                // Bridging MUST stay paused on Satellite Slow-Link even when InternetMode.BRIDGE is set
                val bridgeAttempt =
                    nodeA.activeNostrTransportOrNull?.sendBridged(ByteArray(128) { 0x44 }, 1_800_000_000L)
                assertEquals(SendResult.Unavailable, bridgeAttempt)

                // Short encrypted message + signed receipt MUST travel end-to-end over Satellite Slow-Link
                assertTrue(nodeA.sendMessage(bobOnA.id, "SOS safe at hill shelter") is ServiceResult.Success)
                withTimeout(5_000L) {
                    while (nodeB.observeMessages(aliceOnB.id).first().none { it.body.contains("hill shelter") }) {
                        delay(30)
                    }
                }
                withTimeout(5_000L) {
                    while (
                        nodeA.observeMessages(bobOnA.id).first().none {
                            val st = it.deliveryState
                            st is DeliveryState.Delivered && st.transport == TransportKind.INTERNET_NOSTR
                        }
                    ) {
                        delay(30)
                    }
                }

                // Switching back to Standard mode restores 480B multi-fragment capacity & bridging
                nodeA.setSatelliteSlowLink(false)
                nodeB.setSatelliteSlowLink(false)
                assertEquals(480, nodeA.activeNostrTransportOrNull?.maxPayloadBytes())
                val longText = "Long standard message ".repeat(30)
                assertTrue(nodeA.sendMessage(bobOnA.id, longText) is ServiceResult.Success)
                withTimeout(5_000L) {
                    while (nodeB.observeMessages(aliceOnB.id).first().none { it.body == longText }) {
                        delay(30)
                    }
                }
            } finally {
                nodeA.shutdownAndCloseDatabase()
                nodeB.shutdownAndCloseDatabase()
                relay.shutdown()
                listOf("sat_a_$runId.db", "sat_b_$runId.db").forEach { ctx.deleteDatabase(it) }
                listOf(rootA, rootB).forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `Gap 2 Sneakernet exports real queued messages to signed omb delivers into chat and deduplicates reimport`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val rootA = File(ctx.cacheDir, "ombA_$runId").apply { mkdirs() }
            val rootB = File(ctx.cacheDir, "ombB_$runId").apply { mkdirs() }
            val nodeA = createIsolatedNode(ctx, rootA, "omb_a_$runId.db", wsRelayUrl = null, displayName = "Alice")
            val nodeB = createIsolatedNode(ctx, rootB, "omb_b_$runId.db", wsRelayUrl = null, displayName = "Bob")
            try {
                assertTrue(nodeA.start() is ServiceResult.Success)
                assertTrue(nodeB.start() is ServiceResult.Success)

                val idA = requireNotNull(nodeA.localIdentity.value)
                val idB = requireNotNull(nodeB.localIdentity.value)
                val bobOnA = (nodeA.importContactCard(idB.contactCardPayload) as ServiceResult.Success).value
                val aliceOnB = (nodeB.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value

                // Completely offline: BLE disabled, Internet OFF -> message stays queued
                assertTrue(nodeA.sendMessage(bobOnA.id, "Carried via USB .omb bundle") is ServiceResult.Success)

                val exported = nodeA.exportPendingOmbBundle() as ServiceResult.Success
                val ombBytes = exported.value

                // Tampered bundle signature MUST be rejected
                val tampered =
                    ombBytes.copyOf().also { copy ->
                        copy[copy.lastIndex] = (copy[copy.lastIndex].toInt() xor 0xFF).toByte()
                    }
                assertTrue(nodeB.importOmbBundle(tampered, TransportId.SNEAKERNET) is ServiceResult.Failure)

                // First import on offline Phone B delivers message straight into live chat
                val firstResult = nodeB.importOmbBundle(ombBytes, TransportId.SNEAKERNET)
                val firstImport = (firstResult as ServiceResult.Success).value
                assertEquals(1, firstImport.validatedFrames)
                assertEquals(1, firstImport.newlyDeliveredMessages)
                val msgsAfterFirst = nodeB.observeMessages(aliceOnB.id).first()
                assertEquals(1, msgsAfterFirst.size)
                assertEquals("Carried via USB .omb bundle", msgsAfterFirst[0].body)
                assertTrue(msgsAfterFirst[0].transportsUsed.contains(TransportKind.SNEAKERNET))

                // Re-importing the exact same .omb bundle MUST create zero duplicates
                val secondImport =
                    (nodeB.importOmbBundle(ombBytes, TransportId.SNEAKERNET) as ServiceResult.Success).value
                assertEquals(0, secondImport.newlyDeliveredMessages)
                assertTrue(secondImport.duplicatesDropped >= 1)
                assertEquals(1, nodeB.observeMessages(aliceOnB.id).first().size)
            } finally {
                nodeA.shutdownAndCloseDatabase()
                nodeB.shutdownAndCloseDatabase()
                listOf("omb_a_$runId.db", "omb_b_$runId.db").forEach { ctx.deleteDatabase(it) }
                listOf(rootA, rootB).forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `Gap 3 Animated QR fountain stream delivers real chat message after missed frames with BLE off`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val rootA = File(ctx.cacheDir, "qrA_$runId").apply { mkdirs() }
            val rootB = File(ctx.cacheDir, "qrB_$runId").apply { mkdirs() }
            val nodeA = createIsolatedNode(ctx, rootA, "qr_a_$runId.db", wsRelayUrl = null, displayName = "Alice")
            val nodeB = createIsolatedNode(ctx, rootB, "qr_b_$runId.db", wsRelayUrl = null, displayName = "Bob")
            try {
                assertTrue(nodeA.start() is ServiceResult.Success)
                assertTrue(nodeB.start() is ServiceResult.Success)

                val idA = requireNotNull(nodeA.localIdentity.value)
                val idB = requireNotNull(nodeB.localIdentity.value)
                val bobOnA = (nodeA.importContactCard(idB.contactCardPayload) as ServiceResult.Success).value
                val aliceOnB = (nodeB.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value

                assertTrue(nodeA.sendMessage(bobOnA.id, "Sent over Animated Fountain QR!") is ServiceResult.Success)
                val ombBytes = (nodeA.exportPendingOmbBundle() as ServiceResult.Success).value
                val cryptoA = requireNotNull(nodeA.activeCryptoOrNull)
                val cryptoB = requireNotNull(nodeB.activeCryptoOrNull)

                val frames =
                    AnimatedQrTransferController.encodePayloadToQrFrames(
                        crypto = cryptoA,
                        payloadBytes = ombBytes,
                        blockSize = 180,
                        repairFrameCount = 14,
                    )
                // Deliberately drop ~33% of frames (simulating missed camera frames)
                val scannedStrings = frames.filterIndexed { i, _ -> i % 3 != 1 }.map { it.encodeToQrText() }
                val rxController =
                    AnimatedQrTransferController(AnimatedQrTransferController.coreFountainDecoderBridge(cryptoB))
                val reconstructed = scannedStrings.firstNotNullOfOrNull { rxController.onScannedQrText(it) }
                assertTrue("Expected fountain QR reconstruction after dropped frames", reconstructed != null)

                val imported =
                    (
                        nodeB.importOmbBundle(
                            requireNotNull(reconstructed),
                            TransportId.QR_OPTICAL,
                        ) as ServiceResult.Success
                    ).value
                assertEquals(1, imported.newlyDeliveredMessages)
                val chat = nodeB.observeMessages(aliceOnB.id).first()
                assertEquals(1, chat.size)
                assertEquals("Sent over Animated Fountain QR!", chat[0].body)
                assertTrue(chat[0].transportsUsed.contains(TransportKind.QR_OPTICAL))
            } finally {
                nodeA.shutdownAndCloseDatabase()
                nodeB.shutdownAndCloseDatabase()
                listOf("qr_a_$runId.db", "qr_b_$runId.db").forEach { ctx.deleteDatabase(it) }
                listOf(rootA, rootB).forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `Gap 4 Android NFC NDEF intent parses contact card and imports into live contacts`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val rootA = File(ctx.cacheDir, "nfcA_$runId").apply { mkdirs() }
            val rootB = File(ctx.cacheDir, "nfcB_$runId").apply { mkdirs() }
            val nodeA = createIsolatedNode(ctx, rootA, "nfc_a_$runId.db", wsRelayUrl = null, displayName = "Alice")
            val nodeB = createIsolatedNode(ctx, rootB, "nfc_b_$runId.db", wsRelayUrl = null, displayName = "Bob")
            try {
                assertTrue(nodeA.start() is ServiceResult.Success)
                assertTrue(nodeB.start() is ServiceResult.Success)

                val idA = requireNotNull(nodeA.localIdentity.value)
                // Cross-check core NDEF codec parity
                val cryptoA = requireNotNull(nodeA.activeCryptoOrNull)
                val ndefMsg = requireNotNull(NfcContactExchangeAdapter.buildContactNdefMessage(idA.contactCardPayload))
                assertEquals(idA.contactCardPayload, NfcContactPayloadCodec.extractContactUri(ndefMsg.toByteArray()))
                val decodedCard = NfcContactPayloadCodec.decodeAndValidateContactNdef(cryptoA, ndefMsg.toByteArray())
                assertEquals("Alice", decodedCard.displayName)

                // Simulate Android ACTION_NDEF_DISCOVERED tag tap carrying Alice's NdefMessage
                val tapIntent =
                    Intent(NfcAdapter.ACTION_NDEF_DISCOVERED).apply {
                        putExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, arrayOf(ndefMsg))
                    }
                val parsed = AndroidNfcContactReader.parseNdefFromIntent(tapIntent)
                assertTrue(parsed is NfcContactResult.ContactCardUri)
                val uri = (parsed as NfcContactResult.ContactCardUri).uri

                val imported = (nodeB.importContactCard(uri) as ServiceResult.Success).value
                assertEquals(idA.fingerprint, imported.fingerprint)
                assertEquals("Alice", imported.displayName)
                withTimeout(2_000L) {
                    while (nodeB.contacts.value.none { it.fingerprint == idA.fingerprint }) {
                        delay(20)
                    }
                }
            } finally {
                nodeA.shutdownAndCloseDatabase()
                nodeB.shutdownAndCloseDatabase()
                listOf("nfc_a_$runId.db", "nfc_b_$runId.db").forEach { ctx.deleteDatabase(it) }
                listOf(rootA, rootB).forEach { it.deleteRecursively() }
            }
        }
}
