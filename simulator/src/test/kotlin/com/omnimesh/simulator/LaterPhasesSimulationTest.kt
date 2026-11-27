package com.omnimesh.simulator

import com.omnimesh.core.bundle.OmbBundleCodec
import com.omnimesh.core.compact.LoraNarrowLinkProfile
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.envelope.EnvelopeProcessor
import com.omnimesh.core.envelope.TextChatData
import com.omnimesh.core.envelope.WireFrameCodec
import com.omnimesh.core.service.CoreMessagingService
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactTrustState
import com.omnimesh.core.store.InMemoryContactStore
import com.omnimesh.core.store.InMemoryKeyStore
import com.omnimesh.core.store.InMemoryMessageStore
import com.omnimesh.core.store.InMemoryQueueStore
import com.omnimesh.core.store.InMemorySeenCache
import com.omnimesh.core.store.InMemorySettingsStore
import com.omnimesh.core.store.StoredContact
import com.omnimesh.core.transport.InboundFrame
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

private class FixedSimClock(
    var wallMs: Long = 1_795_694_400_000L,
) : OmniClock {
    override fun nowWallMs(): Long = wallMs

    override fun nowMonotonicMs(): Long = wallMs
}

class LaterPhasesSimulationTest {
    private val crypto = LazySodiumJvmBackend()

    @Test
    fun `Phase 2 zero-radio sneakernet delivers Alice to USB omb bundle to Carrier C to Bob`(): Unit =
        runBlocking {
            val clock = FixedSimClock()
            val aliceKs = InMemoryKeyStore(crypto)
            val carrierKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)

            val aliceId = aliceKs.getOrCreateIdentity()
            val bobId = bobKs.getOrCreateIdentity()

            val bobMsgStore = InMemoryMessageStore()
            val bobQueue = InMemoryQueueStore(bobMsgStore)
            val bobContacts = InMemoryContactStore(bobMsgStore)
            val aliceFp =
                ProtocolCrypto.deriveFingerprint(
                    crypto,
                    aliceId.ed25519PublicKey.toByteArray(),
                    aliceId.x25519PublicKey.toByteArray(),
                )
            bobContacts.upsertContact(
                StoredContact(
                    ed25519Pk = aliceId.ed25519PublicKey,
                    x25519Pk = aliceId.x25519PublicKey,
                    keyId = aliceId.keyId,
                    displayName = "Alice",
                    trustState = ContactTrustState.VERIFIED,
                    fingerprint = aliceFp,
                    addedAtMs = clock.nowWallMs(),
                ),
            )
            val bobService =
                CoreMessagingService(
                    crypto = crypto,
                    clock = clock,
                    keyStore = bobKs,
                    messageStore = bobMsgStore,
                    queueStore = bobQueue,
                    seenCache = InMemorySeenCache(),
                    contactStore = bobContacts,
                    settingsStore = InMemorySettingsStore(),
                    transports = emptyList(),
                    scope = this,
                )
            bobService.start()

            // 1. Alice seals message offline and exports signed .omb USB bundle
            val sealed =
                EnvelopeProcessor(crypto, aliceKs).sealDirectMessage(
                    bobId.ed25519PublicKey,
                    bobId.x25519PublicKey,
                    bobId.keyId,
                    TextChatData("Delivered via USB stick with zero radio"),
                    clock.nowWallMs(),
                )
            val usbFileFromAlice =
                OmbBundleCodec.exportSignedBundle(crypto, aliceKs, sealed.wireFrames, clock.nowWallMs())

            // 2. Unrelated Carrier C imports .omb (cannot decrypt!), decrements TTL, and re-exports .omb
            val carrierImported =
                OmbBundleCodec.importAndValidateBundle(
                    crypto,
                    usbFileFromAlice,
                    clock.nowWallMs() + 3_600_000L,
                )
            val relayedFrames =
                carrierImported.frames.map { f ->
                    Bytes.copyOf(WireFrameCodec.decrementTtlForRelay(f.toByteArray())!!)
                }
            val usbFileFromCarrier =
                OmbBundleCodec.exportSignedBundle(crypto, carrierKs, relayedFrames, clock.nowWallMs() + 3_600_000L)

            // 3. Bob imports Carrier C's .omb bundle -> verifies, decrypts, delivers message!
            val bobImported =
                OmbBundleCodec.importAndValidateBundle(
                    crypto,
                    usbFileFromCarrier,
                    clock.nowWallMs() + 7_200_000L,
                )
            for (frame in bobImported.frames) {
                bobService.router.onInboundFrame(
                    InboundFrame(
                        transportId = TransportId.FAKE,
                        bytes = frame.toByteArray(),
                        fromPeer = PeerId("usb-sneakernet"),
                        receivedAtMonotonicMs = clock.nowMonotonicMs(),
                        receivedAtWallMs = clock.nowWallMs() + 7_200_000L,
                    ),
                )
            }

            val bobMsgs = bobMsgStore.observeConversation(aliceId.ed25519PublicKey).first()
            assertEquals(1, bobMsgs.size)
            assertEquals("Delivered via USB stick with zero radio", bobMsgs[0].text)
            bobService.stop()
            Unit
        }

    private fun createRelayService(
        clock: OmniClock,
        transport: Transport,
        scope: CoroutineScope,
    ): CoreMessagingService =
        CoreMessagingService(
            crypto = crypto,
            clock = clock,
            keyStore = InMemoryKeyStore(crypto),
            messageStore = InMemoryMessageStore(),
            queueStore = InMemoryQueueStore(InMemoryMessageStore()),
            seenCache = InMemorySeenCache(),
            contactStore = InMemoryContactStore(),
            settingsStore = InMemorySettingsStore(),
            transports = listOf(transport),
            scope = scope,
        )

    @Test
    fun `Phase 5 mixed BLE to LoRa 200B MTU to BLE route delivers encrypted message end to end`(): Unit =
        runBlocking {
            val clock = FixedSimClock()
            val net = VirtualMeshNetwork(this, clock)
            val tPhoneA = net.createNodeTransport(PeerId("PhoneA"), TransportId.BLE, TransportCategory.LOCAL_RADIO, 200)
            val tGw1 = net.createNodeTransport(PeerId("LoRaGW1"), TransportId.BLE, TransportCategory.LOCAL_RADIO, 200)
            val tGw2 = net.createNodeTransport(PeerId("LoRaGW2"), TransportId.BLE, TransportCategory.LOCAL_RADIO, 200)
            val tPhoneB = net.createNodeTransport(PeerId("PhoneB"), TransportId.BLE, TransportCategory.LOCAL_RADIO, 200)

            // Topology: PhoneA --(BLE)-- LoRaGW1 --(LoRa 200B)-- LoRaGW2 --(BLE)-- PhoneB
            val loraLink = LinkProfile(minLatencyMs = 15, maxLatencyMs = 30)
            net.connectBidirectional(PeerId("PhoneA"), PeerId("LoRaGW1"))
            net.connectBidirectional(PeerId("LoRaGW1"), PeerId("LoRaGW2"), loraLink)
            net.connectBidirectional(PeerId("LoRaGW2"), PeerId("PhoneB"))

            val ksA = InMemoryKeyStore(crypto)
            val ksB = InMemoryKeyStore(crypto)
            val idA = ksA.getOrCreateIdentity()
            val idB = ksB.getOrCreateIdentity()

            val msgStoreB = InMemoryMessageStore()
            val contactsB = InMemoryContactStore(msgStoreB)
            val fpA =
                ProtocolCrypto.deriveFingerprint(
                    crypto,
                    idA.ed25519PublicKey.toByteArray(),
                    idA.x25519PublicKey.toByteArray(),
                )
            contactsB.upsertContact(
                StoredContact(
                    ed25519Pk = idA.ed25519PublicKey,
                    x25519Pk = idA.x25519PublicKey,
                    keyId = idA.keyId,
                    displayName = "PhoneA",
                    trustState = ContactTrustState.VERIFIED,
                    fingerprint = fpA,
                    addedAtMs = clock.nowWallMs(),
                ),
            )

            val svcGw1 = createRelayService(clock, tGw1, this)
            val svcGw2 = createRelayService(clock, tGw2, this)
            val svcB =
                CoreMessagingService(
                    crypto = crypto,
                    clock = clock,
                    keyStore = ksB,
                    messageStore = msgStoreB,
                    queueStore = InMemoryQueueStore(msgStoreB),
                    seenCache = InMemorySeenCache(),
                    contactStore = contactsB,
                    settingsStore = InMemorySettingsStore(),
                    transports = listOf(tPhoneB),
                    scope = this,
                )

            tPhoneA.start()
            svcGw1.start()
            svcGw2.start()
            svcB.start()

            // Seal with LoRa 200-byte narrow-link fragmentation profile
            val sealed =
                EnvelopeProcessor(
                    crypto = crypto,
                    keyStore = ksA,
                    canonicalFragPayloadBytes = LoraNarrowLinkProfile.LORA_FRAG_PAYLOAD_BYTES,
                ).sealDirectMessage(
                    recipientEd25519Pk = idB.ed25519PublicKey,
                    recipientX25519Pk = idB.x25519PublicKey,
                    recipientKeyId = idB.keyId,
                    chat = TextChatData("Long-range LoRa SOS"),
                    createdAtMs = clock.nowWallMs(),
                )
            assertTrue(sealed.wireFrames.all { it.size <= LoraNarrowLinkProfile.LORA_MAX_FRAME_BYTES })
            for (frame in sealed.wireFrames) {
                tPhoneA.send(frame.toByteArray(), PeerId("LoRaGW1"))
            }

            repeat(40) {
                if (msgStoreB.observeConversation(idA.ed25519PublicKey).first().isNotEmpty()) return@repeat
                delay(25)
            }

            val deliveredAtB = msgStoreB.observeConversation(idA.ed25519PublicKey).first()
            assertEquals(1, deliveredAtB.size)
            assertEquals("Long-range LoRa SOS", deliveredAtB[0].text)

            tPhoneA.stop()
            svcGw1.stop()
            svcGw2.stop()
            svcB.stop()
            Unit
        }
}
