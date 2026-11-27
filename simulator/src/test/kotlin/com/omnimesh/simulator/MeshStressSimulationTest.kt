package com.omnimesh.simulator

import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.routing.CostBasedTransportSelector
import com.omnimesh.core.routing.SprayAndWaitBudget
import com.omnimesh.core.service.ContactId
import com.omnimesh.core.service.CoreMessagingService
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactTrustState
import com.omnimesh.core.store.InMemoryContactStore
import com.omnimesh.core.store.InMemoryKeyStore
import com.omnimesh.core.store.InMemoryMessageStore
import com.omnimesh.core.store.InMemoryQueueStore
import com.omnimesh.core.store.InMemorySeenCache
import com.omnimesh.core.store.InMemorySettingsStore
import com.omnimesh.core.store.StoredContact
import com.omnimesh.core.store.StoredDeliveryStatus
import com.omnimesh.core.transport.ImpactLevel
import com.omnimesh.core.transport.LatencyClass
import com.omnimesh.core.transport.PeerId
import com.omnimesh.core.transport.PrivacyExposure
import com.omnimesh.core.transport.TransportCategory
import com.omnimesh.core.transport.TransportCost
import com.omnimesh.core.transport.TransportId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

private class StressSimClock(
    var wallMs: Long = 1_795_694_400_000L,
) : OmniClock {
    override fun nowWallMs(): Long = wallMs

    override fun nowMonotonicMs(): Long = wallMs
}

private data class MeshSimNode(
    val peerId: PeerId,
    val keyStore: InMemoryKeyStore,
    val messageStore: InMemoryMessageStore,
    val queueStore: InMemoryQueueStore,
    val contactStore: InMemoryContactStore,
    val transport: FakeTransport,
    val service: CoreMessagingService,
)

class MeshStressSimulationTest {
    private val crypto = LazySodiumJvmBackend()

    private fun buildNode(
        network: VirtualMeshNetwork,
        clock: OmniClock,
        peerName: String,
        scope: CoroutineScope,
    ): MeshSimNode {
        val peerId = PeerId(peerName)
        val ks = InMemoryKeyStore(crypto)
        val msgStore = InMemoryMessageStore()
        val queueStore = InMemoryQueueStore(msgStore)
        val contactStore = InMemoryContactStore(msgStore)
        val transport = network.createNodeTransport(peerId, TransportId.BLE, TransportCategory.LOCAL_RADIO)
        val service =
            CoreMessagingService(
                crypto = crypto,
                clock = clock,
                keyStore = ks,
                messageStore = msgStore,
                queueStore = queueStore,
                seenCache = InMemorySeenCache(),
                contactStore = contactStore,
                settingsStore = InMemorySettingsStore(),
                transports = listOf(transport),
                scope = scope,
            )
        return MeshSimNode(peerId, ks, msgStore, queueStore, contactStore, transport, service)
    }

    private suspend fun addMutualVerifiedContacts(
        a: MeshSimNode,
        b: MeshSimNode,
        nowMs: Long,
    ) {
        val idA = a.keyStore.getOrCreateIdentity()
        val idB = b.keyStore.getOrCreateIdentity()
        val fpA =
            ProtocolCrypto.deriveFingerprint(
                crypto,
                idA.ed25519PublicKey.toByteArray(),
                idA.x25519PublicKey.toByteArray(),
            )
        val fpB =
            ProtocolCrypto.deriveFingerprint(
                crypto,
                idB.ed25519PublicKey.toByteArray(),
                idB.x25519PublicKey.toByteArray(),
            )
        a.contactStore.upsertContact(
            StoredContact(
                idB.ed25519PublicKey,
                idB.x25519PublicKey,
                idB.keyId,
                b.peerId.value,
                ContactTrustState.VERIFIED,
                fpB,
                nowMs,
                nowMs,
            ),
        )
        b.contactStore.upsertContact(
            StoredContact(
                idA.ed25519PublicKey,
                idA.x25519PublicKey,
                idA.keyId,
                a.peerId.value,
                ContactTrustState.VERIFIED,
                fpA,
                nowMs,
                nowMs,
            ),
        )
    }

    @Test
    fun `10-node flaky mesh with 20 percent drop and 15 percent dup delivers end to end with dedupe`(): Unit =
        runBlocking {
            val clock = StressSimClock()
            val network = VirtualMeshNetwork(this, clock, Random(2026))
            val flakyLink =
                LinkProfile(
                    dropProbability = 0.20,
                    duplicateProbability = 0.15,
                    minLatencyMs = 5L,
                    maxLatencyMs = 20L,
                )

            val nodes = (0 until 10).map { i -> buildNode(network, clock, "N$i", this) }

            // Redundant 10-node diamond/ladder topology (3-4 hops from N0 to N9, never direct!)
            val edges =
                listOf(
                    0 to 1,
                    0 to 2,
                    1 to 3,
                    1 to 4,
                    2 to 4,
                    2 to 5,
                    3 to 6,
                    4 to 6,
                    4 to 7,
                    5 to 7,
                    6 to 8,
                    7 to 8,
                    6 to 9,
                    7 to 9,
                    8 to 9,
                )
            for ((u, v) in edges) {
                network.connectBidirectional(nodes[u].peerId, nodes[v].peerId, flakyLink)
            }

            val sender = nodes.first()
            val receiver = nodes.last()
            addMutualVerifiedContacts(sender, receiver, clock.wallMs)
            nodes.forEach { it.service.start() }

            val senderId = sender.keyStore.getOrCreateIdentity()
            val receiverId = receiver.keyStore.getOrCreateIdentity()

            val sendResult =
                sender.service.sendMessage(
                    ContactId(receiverId.ed25519PublicKey.toHexLower()),
                    "10-node flaky emergency beacon",
                )
            assertTrue(sendResult is ServiceResult.Success)
            val sentMsgId = Bytes.fromHex((sendResult as ServiceResult.Success).value.id.value)

            // Allow retries & multi-hop propagation under 20% packet loss
            repeat(20) {
                val deliveredAtReceiver = receiver.messageStore.observeConversation(senderId.ed25519PublicKey).first()
                val senderStatus = sender.messageStore.getMessage(sentMsgId)?.deliveryStatus
                if (deliveredAtReceiver.size == 1 && senderStatus == StoredDeliveryStatus.DELIVERED_CONFIRMED) {
                    return@repeat
                }
                clock.wallMs += 10_000L
                nodes.forEach { node ->
                    node.queueStore.triggerImmediateRetryForPending(clock.wallMs)
                    node.service.router.processDueQueue()
                }
                delay(40)
            }

            val deliveredAtReceiver = receiver.messageStore.observeConversation(senderId.ed25519PublicKey).first()
            assertEquals(
                1,
                deliveredAtReceiver.size,
                "Receiver must deliver exactly once despite duplication & retries",
            )
            assertEquals("10-node flaky emergency beacon", deliveredAtReceiver[0].text)
            assertEquals(
                StoredDeliveryStatus.DELIVERED_CONFIRMED,
                sender.messageStore.getMessage(sentMsgId)?.deliveryStatus,
                "Sender must receive verified end-to-end signed receipt across 10-node flaky mesh",
            )
            // Verify opaque intermediate nodes decrypted zero messages
            for (relay in nodes.subList(1, 9)) {
                val stats = relay.service.router.telemetry()
                assertEquals(0, stats.messagesDelivered)
            }

            nodes.forEach { it.service.stop() }
            Unit
        }

    @Test
    fun `Phase 3 cost-based transport selector and SprayAndWaitBudget rank multi-radio paths properly`(): Unit =
        runBlocking {
            val net = VirtualMeshNetwork(this, StressSimClock())
            val wifi =
                net.createNodeTransport(
                    PeerId("n-wifi"),
                    TransportId.FAKE,
                    TransportCategory.LOCAL_RADIO,
                    cost = TransportCost(LatencyClass.FAST, ImpactLevel.MEDIUM, PrivacyExposure.LOCAL_PROXIMITY, false),
                )
            val ble =
                net.createNodeTransport(
                    PeerId("n-ble"),
                    TransportId.BLE,
                    TransportCategory.LOCAL_RADIO,
                    cost = TransportCost(LatencyClass.MEDIUM, ImpactLevel.LOW, PrivacyExposure.LOCAL_PROXIMITY, false),
                )
            val nostr =
                net.createNodeTransport(
                    PeerId("n-nostr"),
                    TransportId.INTERNET_NOSTR,
                    TransportCategory.INTERNET,
                    cost =
                        TransportCost(
                            LatencyClass.MEDIUM,
                            ImpactLevel.MEDIUM,
                            PrivacyExposure.INTERNET_METADATA,
                            metered = true,
                        ),
                )
            wifi.start()
            ble.start()
            nostr.start()

            // Normal send with Internet OFF picks single lowest-cost local transport (BLE=10 vs WiFi=15)
            val normalOff =
                CostBasedTransportSelector.selectTransports(
                    listOf(nostr, wifi, ble),
                    InternetMode.OFF,
                    urgent = false,
                )
            assertEquals(listOf(ble), normalOff)

            // Urgent send with Internet OFF fans out across all local radios, never internet
            val urgentOff =
                CostBasedTransportSelector.selectTransports(
                    listOf(nostr, wifi, ble),
                    InternetMode.OFF,
                    urgent = true,
                )
            assertEquals(listOf(ble, wifi), urgentOff)

            // Urgent own message with OWN_MESSAGES includes Nostr as lowest-priority fallback
            val urgentOwn =
                CostBasedTransportSelector.selectTransports(
                    listOf(nostr, wifi, ble),
                    InternetMode.OWN_MESSAGES,
                    urgent = true,
                    isRelayedThirdParty = false,
                )
            assertEquals(listOf(ble, wifi, nostr), urgentOwn)

            // Third-party relay with OWN_MESSAGES strictly excludes Nostr; BRIDGE allows it
            val relayOwn =
                CostBasedTransportSelector.selectTransports(
                    listOf(nostr, ble),
                    InternetMode.OWN_MESSAGES,
                    urgent = true,
                    isRelayedThirdParty = true,
                )
            assertEquals(listOf(ble), relayOwn)
            val relayBridge =
                CostBasedTransportSelector.selectTransports(
                    listOf(nostr, ble),
                    InternetMode.BRIDGE,
                    urgent = true,
                    isRelayedThirdParty = true,
                )
            assertEquals(listOf(ble, nostr), relayBridge)

            // Binary Spray-and-Wait bounds copy spread across 10-node encounters
            val budget = SprayAndWaitBudget(initialCopies = 8)
            val id = Bytes.copyOf(ByteArray(16) { 0x33 })
            budget.registerMessage(id)
            assertEquals(4, budget.allocateForRelayHandoff(id)) // keep 4
            assertEquals(2, budget.allocateForRelayHandoff(id)) // keep 2
            assertEquals(1, budget.allocateForRelayHandoff(id)) // keep 1
            assertEquals(0, budget.allocateForRelayHandoff(id)) // wait phase
            budget.markDelivered(id)
            assertEquals(0, budget.remainingCopies(id))

            wifi.stop()
            ble.stop()
            nostr.stop()
            Unit
        }
}
