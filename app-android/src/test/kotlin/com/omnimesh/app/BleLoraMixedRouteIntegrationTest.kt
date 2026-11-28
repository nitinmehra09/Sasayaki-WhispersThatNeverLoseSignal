package com.omnimesh.app

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.omnimesh.app.data.db.OmniMeshDatabase
import com.omnimesh.app.data.keystore.KeyWrappingCipher
import com.omnimesh.core.rotation.KeyRotationManager
import com.omnimesh.core.service.DeliveryState
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.transport.Transport
import com.omnimesh.transport.ble.BleRadioBridge
import com.omnimesh.transport.ble.BleRadioEventListener
import com.omnimesh.transport.ble.BleRadioStartResult
import com.omnimesh.transport.lora.LoraLinkMedium
import com.omnimesh.transport.lora.LoraMeshTransport
import com.omnimesh.transport.lora.LoraRegion
import com.omnimesh.transport.lora.MeshtasticBridgeAdapter
import com.omnimesh.transport.lora.MeshtasticLinkBridge
import com.omnimesh.transport.lora.MeshtasticProtobufCodec
import com.omnimesh.transport.nostr.NostrTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class MixedRouteWrappingCipher : KeyWrappingCipher {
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

/**
 * Isolated BLE mesh graph with explicit neighbor edges so islands cannot communicate over BLE.
 */
private class SegmentedBleFabric(
    private val edges: Set<Pair<String, String>>,
) {
    private val listeners = ConcurrentHashMap<String, BleRadioEventListener>()

    fun bridgeFor(nodeId: String): BleRadioBridge =
        object : BleRadioBridge {
            override fun startRadio(
                ephemeralAdvertisingId: ByteArray,
                listener: BleRadioEventListener,
            ): BleRadioStartResult {
                listeners[nodeId] = listener
                for ((otherId, otherListener) in listeners) {
                    if (otherId != nodeId && areAdjacent(nodeId, otherId)) {
                        listener.onPeerConnected(otherId, 247)
                        otherListener.onPeerConnected(nodeId, 247)
                    }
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
                val target = if (areAdjacent(nodeId, peerToken)) listeners[peerToken] else null
                target?.onChunkReceived(nodeId, chunkBytes.copyOf())
                return target != null
            }
        }

    private fun areAdjacent(
        a: String,
        b: String,
    ): Boolean = (a to b) in edges || (b to a) in edges
}

/**
 * Emulates a two-radio LoRa air channel carrying real Meshtastic protobuf + USB-OTG serial frames.
 */
private class MeshtasticAirChannel {
    var peerTransportB: LoraMeshTransport? = null
    var peerTransportC: LoraMeshTransport? = null
    val packetsBtoC = CopyOnWriteArrayList<ByteArray>()
    val packetsCtoB = CopyOnWriteArrayList<ByteArray>()

    fun linkForNodeB(): MeshtasticLinkBridge =
        object : MeshtasticLinkBridge {
            override suspend fun sendPrivateAppPacket(encryptedPacket: ByteArray): Boolean {
                val decoded = roundTripThroughMeshtasticWire(encryptedPacket)
                packetsBtoC.add(decoded)
                peerTransportC?.onInboundLoraPacket(decoded, peerHint = "lora-node-b")
                return true
            }
        }

    fun linkForNodeC(): MeshtasticLinkBridge =
        object : MeshtasticLinkBridge {
            override suspend fun sendPrivateAppPacket(encryptedPacket: ByteArray): Boolean {
                val decoded = roundTripThroughMeshtasticWire(encryptedPacket)
                packetsCtoB.add(decoded)
                peerTransportB?.onInboundLoraPacket(decoded, peerHint = "lora-node-c")
                return true
            }
        }

    private fun roundTripThroughMeshtasticWire(packet: ByteArray): ByteArray {
        val toRadio = MeshtasticProtobufCodec.encodeToRadioPrivateApp(packet)
        val serialFramed = MeshtasticProtobufCodec.wrapUsbSerialFrame(toRadio)
        val unwrapped = requireNotNull(MeshtasticProtobufCodec.unwrapUsbSerialFrame(serialFramed))
        return requireNotNull(MeshtasticProtobufCodec.decodePrivateAppPayload(unwrapped))
    }
}

/**
 * End-to-end integration tests for Gap 7 (`BLE -> LoRa -> BLE` multi-hop route) and Phase 8
 * identity key rotation on real [AndroidOmniMeshService] nodes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BleLoraMixedRouteIntegrationTest {
    private fun createNode(
        context: Context,
        rootDir: File,
        dbName: String,
        bleBridge: BleRadioBridge,
        displayName: String,
        extraTransports: List<Transport> = emptyList(),
    ): AndroidOmniMeshService {
        val deps =
            AndroidRuntimeDependencies(
                appContext = context,
                cryptoFactory = { TestJcaCryptoBackend() },
                wrappingCipherFactory = { MixedRouteWrappingCipher() },
                bleRadioBridgeFactory = { bleBridge },
                nostrTransportFactory = { NostrTransport(allowCleartextWsForTests = true) },
                extraTransportsFactory = { extraTransports },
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
    fun `Gap 7 encrypted message and signed receipt cross isolated BLE to LoRa to BLE route`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val roots = List(4) { i -> File(ctx.cacheDir, "lora_node_${i}_$runId").apply { mkdirs() } }
            val dbNames = List(4) { i -> "lora_node_${i}_$runId.db" }

            // Strictly isolated BLE islands: {A <-> B} and {C <-> D}; ONLY LoRa connects B <-> C
            val bleFabric = SegmentedBleFabric(edges = setOf("A" to "B", "C" to "D"))
            val air = MeshtasticAirChannel()

            val adapterB =
                MeshtasticBridgeAdapter(air.linkForNodeB()).apply {
                    pairNode("Meshtastic-B", LoraLinkMedium.BLUETOOTH_LE)
                    selectRegion(LoraRegion.IN_865)
                }
            val adapterC =
                MeshtasticBridgeAdapter(air.linkForNodeC()).apply {
                    pairNode("Meshtastic-C", LoraLinkMedium.USB_OTG)
                    selectRegion(LoraRegion.IN_865)
                }
            val loraB = LoraMeshTransport(adapterB).also { air.peerTransportB = it }
            val loraC = LoraMeshTransport(adapterC).also { air.peerTransportC = it }

            val nodeA = createNode(ctx, roots[0], dbNames[0], bleFabric.bridgeFor("A"), "Alice")
            val nodeB = createNode(ctx, roots[1], dbNames[1], bleFabric.bridgeFor("B"), "BridgeB", listOf(loraB))
            val nodeC = createNode(ctx, roots[2], dbNames[2], bleFabric.bridgeFor("C"), "BridgeC", listOf(loraC))
            val nodeD = createNode(ctx, roots[3], dbNames[3], bleFabric.bridgeFor("D"), "Dave")
            val nodes = listOf(nodeA, nodeB, nodeC, nodeD)

            try {
                nodes.forEach { assertTrue(it.start() is ServiceResult.Success) }

                val idA = requireNotNull(nodeA.localIdentity.value)
                val idD = requireNotNull(nodeD.localIdentity.value)
                val daveOnA = (nodeA.importContactCard(idD.contactCardPayload) as ServiceResult.Success).value
                val aliceOnD = (nodeD.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value
                assertTrue(nodeA.markContactVerified(daveOnA.id, idD.fingerprint) is ServiceResult.Success)
                assertTrue(nodeD.markContactVerified(aliceOnD.id, idA.fingerprint) is ServiceResult.Success)

                // Alice sends encrypted chat message over BLE -> BridgeB -> LoRa -> BridgeC -> BLE -> Dave
                val body = "Supply drop confirmed at ridge camp"
                assertTrue(nodeA.sendMessage(daveOnA.id, body) is ServiceResult.Success)

                withTimeout(5_000L) {
                    while (nodeD.observeMessages(aliceOnD.id).first().none { it.body == body }) {
                        delay(25)
                    }
                }

                // Dave's signed receipt MUST travel back over BLE -> BridgeC -> LoRa -> BridgeB -> BLE -> Alice
                withTimeout(5_000L) {
                    while (
                        nodeA.observeMessages(daveOnA.id).first().none { it.deliveryState is DeliveryState.Delivered }
                    ) {
                        delay(25)
                    }
                }

                // Every LoRa radio packet MUST obey <= 200 B Meshtastic narrow-link cap
                assertTrue("Expected >= 3 LoRa packets B->C", air.packetsBtoC.size >= 3)
                assertTrue("Expected >= 3 LoRa packets C->B", air.packetsCtoB.size >= 3)
                assertTrue(air.packetsBtoC.all { it.size in 1..MeshtasticBridgeAdapter.MAX_LORA_PACKET_BYTES })
                assertTrue(air.packetsCtoB.all { it.size in 1..MeshtasticBridgeAdapter.MAX_LORA_PACKET_BYTES })
            } finally {
                nodes.forEach { it.shutdownAndCloseDatabase() }
                dbNames.forEach { ctx.deleteDatabase(it) }
                roots.forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `Phase 8 local key rotation emits dual-signed verifiable statement and updates identity`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val root = File(ctx.cacheDir, "rot_$runId").apply { mkdirs() }
            val dbName = "rot_$runId.db"
            val bleFabric = SegmentedBleFabric(edges = emptySet())
            val node = createNode(ctx, root, dbName, bleFabric.bridgeFor("A"), "Alice")
            try {
                assertTrue(node.start() is ServiceResult.Success)
                val before = requireNotNull(node.localIdentity.value)
                val crypto = requireNotNull(node.activeCryptoOrNull)
                val now = System.currentTimeMillis()

                val stmt = node.rotateIdentityAndSignStatement(issuedAtMs = now, expiresAtMs = now + 86_400_000L)
                assertNotNull(stmt)
                val verified = KeyRotationManager.verifyStatement(crypto, requireNotNull(stmt), now)
                assertTrue("Dual-signed key rotation statement must verify", verified)
                assertNotEquals(stmt.oldKeyId, stmt.newKeyId)

                val after = requireNotNull(node.localIdentity.value)
                assertEquals("Alice", after.displayName)
                assertNotEquals(before.fingerprint, after.fingerprint)
            } finally {
                node.shutdownAndCloseDatabase()
                ctx.deleteDatabase(dbName)
                root.deleteRecursively()
            }
        }
}
