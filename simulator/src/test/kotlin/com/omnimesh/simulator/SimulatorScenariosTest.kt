package com.omnimesh.simulator

import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.service.CoreMessagingService
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.store.InMemoryContactStore
import com.omnimesh.core.store.InMemoryKeyStore
import com.omnimesh.core.store.InMemoryMessageStore
import com.omnimesh.core.store.InMemoryQueueStore
import com.omnimesh.core.store.InMemorySeenCache
import com.omnimesh.core.store.InMemorySettingsStore
import com.omnimesh.core.store.StoredContact
import com.omnimesh.core.store.StoredDeliveryStatus
import com.omnimesh.core.transport.PeerId
import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportCategory
import com.omnimesh.core.transport.TransportId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private class SimClock(
    var wallMs: Long = 1_795_694_400_000L,
    var monoMs: Long = 1_000L,
) : OmniClock {
    override fun nowWallMs(): Long = wallMs

    override fun nowMonotonicMs(): Long = monoMs
}

private data class SimNode(
    val name: String,
    val peerId: PeerId,
    val keyStore: InMemoryKeyStore,
    val messageStore: InMemoryMessageStore,
    val queueStore: InMemoryQueueStore,
    val seenCache: InMemorySeenCache,
    val contactStore: InMemoryContactStore,
    val settingsStore: InMemorySettingsStore,
    val service: CoreMessagingService,
)

class SimulatorScenariosTest {
    private val crypto = LazySodiumJvmBackend()

    private suspend fun createSimNode(
        name: String,
        peerId: PeerId,
        transports: List<Transport>,
        clock: OmniClock,
        scope: CoroutineScope,
    ): SimNode {
        val ks = InMemoryKeyStore(crypto)
        val ms = InMemoryMessageStore()
        val qs = InMemoryQueueStore(ms)
        val sc = InMemorySeenCache()
        val cs = InMemoryContactStore(ms)
        val ss = InMemorySettingsStore()
        val svc =
            CoreMessagingService(
                crypto = crypto,
                clock = clock,
                keyStore = ks,
                messageStore = ms,
                queueStore = qs,
                seenCache = sc,
                contactStore = cs,
                settingsStore = ss,
                transports = transports,
                scope = scope,
                initialDisplayName = name,
            )
        return SimNode(name, peerId, ks, ms, qs, sc, cs, ss, svc)
    }

    private suspend fun addMutualContacts(
        a: SimNode,
        b: SimNode,
        nowMs: Long,
    ) {
        val aId = a.keyStore.getOrCreateIdentity()
        val bId = b.keyStore.getOrCreateIdentity()
        val aFp =
            ProtocolCrypto.deriveFingerprint(
                crypto,
                aId.ed25519PublicKey.toByteArray(),
                aId.x25519PublicKey.toByteArray(),
            )
        val bFp =
            ProtocolCrypto.deriveFingerprint(
                crypto,
                bId.ed25519PublicKey.toByteArray(),
                bId.x25519PublicKey.toByteArray(),
            )
        a.contactStore.upsertContact(
            StoredContact(
                bId.ed25519PublicKey,
                bId.x25519PublicKey,
                bId.keyId,
                b.name,
                com.omnimesh.core.store.ContactTrustState.VERIFIED,
                bFp,
                nowMs,
            ),
        )
        b.contactStore.upsertContact(
            StoredContact(
                aId.ed25519PublicKey,
                aId.x25519PublicKey,
                aId.keyId,
                a.name,
                com.omnimesh.core.store.ContactTrustState.VERIFIED,
                aFp,
                nowMs,
            ),
        )
    }

    @Test
    fun `FakeTransport passes full shared TransportConformanceSuite TC-01 through TC-10`() =
        runBlocking {
            TransportConformanceSuite.runAllCommonChecks(
                scope = this,
                createHarness = {
                    val net = VirtualMeshNetwork(this)
                    val a = net.createNodeTransport(PeerId("node-a"))
                    val b = net.createNodeTransport(PeerId("node-b"))
                    net.connectBidirectional(PeerId("node-a"), PeerId("node-b"))
                    object : TransportPairHarness {
                        override val nodeA: Transport = a
                        override val nodeB: Transport = b
                    }
                },
            )
        }

    @Test
    fun `A to B to C multi-hop delivers encrypted message and signed receipt while relay B stays opaque`(): Unit =
        runBlocking {
            val clock = SimClock()
            val net = VirtualMeshNetwork(this, clock)
            val tA = net.createNodeTransport(PeerId("A"), TransportId.BLE, TransportCategory.LOCAL_RADIO)
            val tB = net.createNodeTransport(PeerId("B"), TransportId.BLE, TransportCategory.LOCAL_RADIO)
            val tC = net.createNodeTransport(PeerId("C"), TransportId.BLE, TransportCategory.LOCAL_RADIO)
            // Linear chain A -- B -- C (NO direct link between A and C!)
            net.connectBidirectional(PeerId("A"), PeerId("B"))
            net.connectBidirectional(PeerId("B"), PeerId("C"))

            val nodeA = createSimNode("Alice", PeerId("A"), listOf(tA), clock, this)
            val nodeB = createSimNode("RelayBob", PeerId("B"), listOf(tB), clock, this)
            val nodeC = createSimNode("Carol", PeerId("C"), listOf(tC), clock, this)
            addMutualContacts(nodeA, nodeC, clock.nowWallMs())

            nodeA.service.start()
            nodeB.service.start()
            nodeC.service.start()

            val carolContact =
                nodeA.contactStore.getByEd25519Pk(
                    nodeC.keyStore.getOrCreateIdentity().ed25519PublicKey,
                )!!
            val sent = nodeA.service.router.enqueueAndSendChat(carolContact, "Multi-hop SOS via RelayBob")

            // Allow coroutine relay hops + return receipt hops
            repeat(30) {
                val msgAtA = nodeA.messageStore.getMessage(sent.msgId)
                if (msgAtA?.deliveryStatus == StoredDeliveryStatus.DELIVERED_CONFIRMED) return@repeat
                delay(25)
            }

            // Carol received decrypted text exactly once
            val carolMsgs =
                nodeC.messageStore
                    .observeConversation(
                        nodeA.keyStore.getOrCreateIdentity().ed25519PublicKey,
                    ).first()
            assertEquals(1, carolMsgs.size)
            assertEquals("Multi-hop SOS via RelayBob", carolMsgs[0].text)

            // RelayBob forwarded opaquely and decrypted ZERO messages
            assertEquals(
                0,
                nodeB.service.router
                    .telemetry()
                    .messagesDelivered,
            )
            assertTrue(
                nodeB.service.router
                    .telemetry()
                    .framesRelayed >= 1,
            )

            // Alice confirmed delivery via Carol's signed encrypted receipt!
            val finalAtA = nodeA.messageStore.getMessage(sent.msgId)
            assertEquals(StoredDeliveryStatus.DELIVERED_CONFIRMED, finalAtA?.deliveryStatus)

            nodeA.service.stop()
            nodeB.service.stop()
            nodeC.service.stop()
            Unit
        }

    @Test
    fun `save-before-send survives simulated restart and delivers once when link reconnects`(): Unit =
        runBlocking {
            val clock = SimClock()
            val net = VirtualMeshNetwork(this, clock)
            val tA = net.createNodeTransport(PeerId("A"), TransportId.BLE, TransportCategory.LOCAL_RADIO)
            val tB = net.createNodeTransport(PeerId("B"), TransportId.BLE, TransportCategory.LOCAL_RADIO)
            // Initially DISCONNECTED!

            val nodeA = createSimNode("Alice", PeerId("A"), listOf(tA), clock, this)
            val nodeB = createSimNode("Bob", PeerId("B"), listOf(tB), clock, this)
            addMutualContacts(nodeA, nodeB, clock.nowWallMs())
            nodeA.service.start()
            nodeB.service.start()

            val bobContact = nodeA.contactStore.getByEd25519Pk(nodeB.keyStore.getOrCreateIdentity().ed25519PublicKey)!!
            val queued = nodeA.service.router.enqueueAndSendChat(bobContact, "Queued during blackout")
            assertEquals(StoredDeliveryStatus.QUEUED, queued.deliveryStatus)

            // Simulate app restart on Alice (stop -> reconnect link -> start with same persistent stores)
            nodeA.service.stop()
            net.connectBidirectional(PeerId("A"), PeerId("B"))
            nodeA.service.start()

            repeat(30) {
                if (nodeA.messageStore.getMessage(queued.msgId)?.deliveryStatus ==
                    StoredDeliveryStatus.DELIVERED_CONFIRMED
                ) {
                    return@repeat
                }
                delay(25)
            }

            val bobMsgs =
                nodeB.messageStore
                    .observeConversation(
                        nodeA.keyStore.getOrCreateIdentity().ed25519PublicKey,
                    ).first()
            assertEquals(1, bobMsgs.size)
            assertEquals("Queued during blackout", bobMsgs[0].text)
            assertEquals(
                StoredDeliveryStatus.DELIVERED_CONFIRMED,
                nodeA.messageStore.getMessage(queued.msgId)?.deliveryStatus,
            )

            nodeA.service.stop()
            nodeB.service.stop()
            Unit
        }

    @Test
    fun `same message arriving over both virtual BLE and virtual internet appears exactly once`(): Unit =
        runBlocking {
            val clock = SimClock()
            val bleNet = VirtualMeshNetwork(this, clock)
            val inetNet = VirtualMeshNetwork(this, clock)

            val aBle = bleNet.createNodeTransport(PeerId("A"), TransportId.BLE, TransportCategory.LOCAL_RADIO)
            val bBle = bleNet.createNodeTransport(PeerId("B"), TransportId.BLE, TransportCategory.LOCAL_RADIO)
            bleNet.connectBidirectional(PeerId("A"), PeerId("B"))

            val aInet = inetNet.createNodeTransport(PeerId("A"), TransportId.INTERNET_NOSTR, TransportCategory.INTERNET)
            val bInet = inetNet.createNodeTransport(PeerId("B"), TransportId.INTERNET_NOSTR, TransportCategory.INTERNET)
            inetNet.connectBidirectional(PeerId("A"), PeerId("B"))

            val nodeA = createSimNode("Alice", PeerId("A"), listOf(aBle, aInet), clock, this)
            val nodeB = createSimNode("Bob", PeerId("B"), listOf(bBle, bInet), clock, this)
            addMutualContacts(nodeA, nodeB, clock.nowWallMs())

            nodeA.service.start()
            nodeB.service.start()
            nodeA.service.setInternetMode(InternetMode.OWN_MESSAGES, acknowledgedFirstUseDisclosure = true)
            nodeB.service.setInternetMode(InternetMode.OWN_MESSAGES, acknowledgedFirstUseDisclosure = true)

            val bobContact = nodeA.contactStore.getByEd25519Pk(nodeB.keyStore.getOrCreateIdentity().ed25519PublicKey)!!
            nodeA.service.router.enqueueAndSendChat(bobContact, "Dual-path dedupe test")
            delay(150)

            val bobMsgs =
                nodeB.messageStore
                    .observeConversation(
                        nodeA.keyStore.getOrCreateIdentity().ed25519PublicKey,
                    ).first()
            assertEquals(1, bobMsgs.size, "Duplicate delivery across BLE + Internet must surface exactly once")
            assertTrue(
                nodeB.service.router
                    .telemetry()
                    .duplicateFragmentsDropped >= 1,
            )

            nodeA.service.stop()
            nodeB.service.stop()
            Unit
        }
}
