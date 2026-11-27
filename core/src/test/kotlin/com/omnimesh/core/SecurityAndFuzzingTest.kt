package com.omnimesh.core

import com.omnimesh.core.bundle.OmbBundleCodec
import com.omnimesh.core.compact.TinyAudioFrameCodec
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.envelope.ContactCardData
import com.omnimesh.core.envelope.ContactCardUriCodec
import com.omnimesh.core.envelope.EnvelopeProcessor
import com.omnimesh.core.envelope.PlaintextContainerCodec
import com.omnimesh.core.envelope.ProtoCodec
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.envelope.ProtocolException
import com.omnimesh.core.envelope.TextChatData
import com.omnimesh.core.fountain.FountainFrame
import com.omnimesh.core.nfc.NfcContactPayloadCodec
import com.omnimesh.core.publicmode.AmateurRadioPublicCodec
import com.omnimesh.core.publicmode.EncryptedPayloadForbiddenInPublicModeException
import com.omnimesh.core.routing.BatteryStatus
import com.omnimesh.core.routing.BridgePolicyLimits
import com.omnimesh.core.routing.InboundOutcome
import com.omnimesh.core.routing.MeshAbuseGuard
import com.omnimesh.core.routing.MeshRouter
import com.omnimesh.core.service.ContactId
import com.omnimesh.core.service.ContactRelation
import com.omnimesh.core.service.CoreMessagingService
import com.omnimesh.core.service.DisclosureType
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.ServiceError
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.service.VerificationStatus
import com.omnimesh.core.service.WipeState
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactTrustState
import com.omnimesh.core.store.InMemoryContactStore
import com.omnimesh.core.store.InMemoryKeyStore
import com.omnimesh.core.store.InMemoryMessageStore
import com.omnimesh.core.store.InMemoryQueueStore
import com.omnimesh.core.store.InMemorySeenCache
import com.omnimesh.core.store.InMemorySettingsStore
import com.omnimesh.core.store.StoredContact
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
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private class MutableTestClock(
    var wallMs: Long = 1_795_694_400_000L,
) : OmniClock {
    override fun nowWallMs(): Long = wallMs

    override fun nowMonotonicMs(): Long = wallMs
}

private class RecordingNostrTransport : NostrTransportControl {
    override val id: TransportId = TransportId.INTERNET_NOSTR
    override val category: TransportCategory = TransportCategory.INTERNET

    private val _state = MutableStateFlow(TransportState.STOPPED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _isAvailable = MutableStateFlow(false)
    override val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _unavailabilityReason = MutableStateFlow(TransportUnavailabilityReason.INTERNET_DISABLED)
    override val unavailabilityReason: StateFlow<TransportUnavailabilityReason> = _unavailabilityReason.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<PeerId>>(emptySet())
    override val connectedPeers: StateFlow<Set<PeerId>> = _connectedPeers.asStateFlow()

    private val _inboundFrames = MutableSharedFlow<InboundFrame>(extraBufferCapacity = 64)
    override val inboundFrames: SharedFlow<InboundFrame> = _inboundFrames.asSharedFlow()

    var lastConfig: NostrSubscriptionConfig = NostrSubscriptionConfig()
    val bridgedFrames = mutableListOf<ByteArray>()
    val addressedFrames = mutableListOf<Pair<String, ByteArray>>()
    var stopCount: Int = 0

    override fun maxPayloadBytes(): Int = ProtocolConstants.MAX_V1_FRAME_BYTES

    override fun estimatedCost(): TransportCost =
        TransportCost(LatencyClass.MEDIUM, ImpactLevel.MEDIUM, PrivacyExposure.INTERNET_METADATA, metered = true)

    override suspend fun start() {
        if (lastConfig.mode == InternetMode.OFF) return
        _state.value = TransportState.RUNNING
        _isAvailable.value = true
        _unavailabilityReason.value = TransportUnavailabilityReason.NONE
    }

    override suspend fun stop() {
        stopCount++
        _state.value = TransportState.STOPPED
        _isAvailable.value = false
        _unavailabilityReason.value = TransportUnavailabilityReason.INTERNET_DISABLED
    }

    override suspend fun send(
        frame: ByteArray,
        peer: PeerId?,
    ): SendResult = if (_isAvailable.value) SendResult.Sent else SendResult.Unavailable

    override suspend fun configure(config: NostrSubscriptionConfig) {
        lastConfig = config
        if (config.mode == InternetMode.OFF) {
            _isAvailable.value = false
            _state.value = TransportState.STOPPED
            _unavailabilityReason.value = TransportUnavailabilityReason.INTERNET_DISABLED
        }
    }

    override suspend fun sendAddressed(
        frame: ByteArray,
        recipientMailboxTag: String,
        relayExpirySec: Long,
    ): SendResult =
        if (_isAvailable.value) {
            addressedFrames.add(recipientMailboxTag to frame.copyOf())
            SendResult.Sent
        } else {
            SendResult.Unavailable
        }

    override suspend fun sendBridged(
        frame: ByteArray,
        relayExpirySec: Long,
    ): SendResult =
        if (_isAvailable.value) {
            bridgedFrames.add(frame.copyOf())
            SendResult.Sent
        } else {
            SendResult.Unavailable
        }
}

class SecurityAndFuzzingTest {
    private val crypto = TestLazySodiumBackend()

    @Test
    fun `internet auto-off timer shuts down Nostr transport when deadline expires`() =
        runTest {
            val clock = MutableTestClock()
            val ks = InMemoryKeyStore(crypto)
            val msgStore = InMemoryMessageStore()
            val queueStore = InMemoryQueueStore(msgStore)
            val settingsStore = InMemorySettingsStore()
            val nostr = RecordingNostrTransport()

            val service =
                CoreMessagingService(
                    crypto = crypto,
                    clock = clock,
                    keyStore = ks,
                    messageStore = msgStore,
                    queueStore = queueStore,
                    seenCache = InMemorySeenCache(),
                    contactStore = InMemoryContactStore(msgStore),
                    settingsStore = settingsStore,
                    transports = listOf(nostr),
                    scope = backgroundScope,
                )
            service.start()

            // Enabling without first-use disclosure is refused
            val denied = service.setInternetMode(InternetMode.OWN_MESSAGES)
            assertEquals(
                ServiceResult.Failure(ServiceError.DisclosureRequired(DisclosureType.INTERNET_FIRST_USE)),
                denied,
            )
            assertEquals(TransportState.STOPPED, nostr.state.value)

            // Enable OWN_MESSAGES with 1-hour auto-off timer
            val enabled =
                service.setInternetMode(
                    mode = InternetMode.OWN_MESSAGES,
                    acknowledgedFirstUseDisclosure = true,
                    autoOffDurationMillis = 3_600_000L,
                )
            assertTrue(enabled is ServiceResult.Success)
            assertEquals(TransportState.RUNNING, nostr.state.value)
            assertEquals(clock.wallMs + 3_600_000L, settingsStore.getSettings().autoOffAtEpochMillis)

            // Advance clock past auto-off deadline -> router enforces OFF & stops internet transport
            clock.wallMs += 3_600_001L
            service.router.processDueQueue()
            assertEquals(InternetMode.OFF, settingsStore.getSettings().internetMode)
            assertEquals(TransportState.STOPPED, nostr.state.value)
            assertEquals(InternetMode.OFF, nostr.lastConfig.mode)
            assertTrue(nostr.stopCount >= 1)
            service.stop()
        }

    @Test
    fun `bridge mode enforces separate opt-in disclosure, battery floor, and hourly byte budget`() =
        runTest {
            val clock = MutableTestClock()
            val aliceKs = InMemoryKeyStore(crypto)
            val bridgeKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val bobId = bobKs.getOrCreateIdentity()

            val msgStore = InMemoryMessageStore()
            val queueStore = InMemoryQueueStore(msgStore)
            val settingsStore = InMemorySettingsStore()
            val nostr = RecordingNostrTransport()
            var battery = BatteryStatus(percent = 15, isCharging = false)

            val service =
                CoreMessagingService(
                    crypto = crypto,
                    clock = clock,
                    keyStore = bridgeKs,
                    messageStore = msgStore,
                    queueStore = queueStore,
                    seenCache = InMemorySeenCache(),
                    contactStore = InMemoryContactStore(msgStore),
                    settingsStore = settingsStore,
                    transports = listOf(nostr),
                    scope = backgroundScope,
                )
            service.start()

            // Requires explicit BRIDGE_OPT_IN even after INTERNET_FIRST_USE is accepted
            val needBridge =
                service.setInternetMode(
                    mode = InternetMode.BRIDGE,
                    acknowledgedFirstUseDisclosure = true,
                    acknowledgedBridgeDisclosure = false,
                )
            assertEquals(
                ServiceResult.Failure(ServiceError.DisclosureRequired(DisclosureType.BRIDGE_OPT_IN)),
                needBridge,
            )

            // Test router with low-battery unplugged provider and tight bridge byte cap
            val tightGuard = MeshAbuseGuard(BridgePolicyLimits(maxBridgedBytesPerHour = 600L))
            val router =
                MeshRouter(
                    crypto = crypto,
                    clock = clock,
                    keyStore = bridgeKs,
                    messageStore = msgStore,
                    queueStore = queueStore,
                    seenCache = InMemorySeenCache(),
                    contactStore = InMemoryContactStore(msgStore),
                    settingsStore = settingsStore,
                    transports = listOf(nostr),
                    abuseGuard = tightGuard,
                    batteryProvider = { battery },
                )
            settingsStore.markInternetDisclosureAccepted()
            settingsStore.markBridgeOptInAccepted()
            settingsStore.updateInternetMode(InternetMode.BRIDGE, autoOffAtEpochMillis = null)
            router.syncNostrConfiguration()
            nostr.start()

            val env = EnvelopeProcessor(crypto, aliceKs)
            val msg1 =
                env.sealDirectMessage(
                    bobId.ed25519PublicKey,
                    bobId.x25519PublicKey,
                    bobId.keyId,
                    TextChatData("Third-party bridge frame 1"),
                    clock.wallMs,
                )
            val frame1 = msg1.wireFrames[0].toByteArray()

            // Unplugged at 15% battery -> bridge forwarding paused (0 bridged frames sent)
            router.onInboundFrame(InboundFrame(TransportId.BLE, frame1, PeerId("ble-1"), clock.wallMs, clock.wallMs))
            assertEquals(0, nostr.bridgedFrames.size)

            // Plug in / charge battery -> queued relay frame forwards over Nostr bridge
            battery = BatteryStatus(percent = 50, isCharging = true)
            queueStore.triggerImmediateRetryForPending(clock.wallMs)
            router.processDueQueue()
            assertEquals(1, nostr.bridgedFrames.size)

            // Second frame exceeds 600-byte hourly bridge cap -> blocked by budget!
            val msg2 =
                env.sealDirectMessage(
                    bobId.ed25519PublicKey,
                    bobId.x25519PublicKey,
                    bobId.keyId,
                    TextChatData("Third-party bridge frame 2 over budget"),
                    clock.wallMs + 1_000L,
                )
            val frame2 = msg2.wireFrames[0].toByteArray()
            router.onInboundFrame(InboundFrame(TransportId.BLE, frame2, PeerId("ble-1"), clock.wallMs, clock.wallMs))
            assertEquals(1, nostr.bridgedFrames.size)
            service.stop()
        }

    @Test
    fun `trust boundaries enforce blocked drop, key-change warning, and panic wipe`() =
        runTest {
            val clock = MutableTestClock()
            val aliceKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val aliceId = aliceKs.getOrCreateIdentity()
            val bobId = bobKs.getOrCreateIdentity()

            val msgStore = InMemoryMessageStore()
            val queueStore = InMemoryQueueStore(msgStore)
            val contactStore = InMemoryContactStore(msgStore)
            var wipedFiles = false

            val service =
                CoreMessagingService(
                    crypto = crypto,
                    clock = clock,
                    keyStore = bobKs,
                    messageStore = msgStore,
                    queueStore = queueStore,
                    seenCache = InMemorySeenCache(),
                    contactStore = contactStore,
                    settingsStore = InMemorySettingsStore(),
                    transports = emptyList(),
                    scope = backgroundScope,
                    storageFileWiper = { wipedFiles = true },
                )
            service.start()

            val aliceFp =
                ProtocolCrypto.deriveFingerprint(
                    crypto,
                    aliceId.ed25519PublicKey.toByteArray(),
                    aliceId.x25519PublicKey.toByteArray(),
                )
            contactStore.upsertContact(
                StoredContact(
                    ed25519Pk = aliceId.ed25519PublicKey,
                    x25519Pk = aliceId.x25519PublicKey,
                    keyId = aliceId.keyId,
                    displayName = "Alice",
                    trustState = ContactTrustState.VERIFIED,
                    fingerprint = aliceFp,
                    addedAtMs = clock.wallMs,
                    verifiedAtMs = clock.wallMs,
                ),
            )
            val aliceContactId = ContactId(aliceId.ed25519PublicKey.toHexLower())

            // 1. Key-change warning on same Ed25519 with changed X25519 key
            val newAliceX = crypto.x25519GenerateKeyPair()
            val keyChangeAdd =
                service.addContactManually(
                    "Alice",
                    aliceId.ed25519PublicKey.toHexLower(),
                    Bytes.copyOf(newAliceX.publicKey).toHexLower(),
                )
            assertTrue(keyChangeAdd is ServiceResult.Success)
            val keyChangeRecord = (keyChangeAdd as ServiceResult.Success).value
            assertEquals(VerificationStatus.KEY_CHANGED, keyChangeRecord.verificationStatus)

            val accepted = service.acknowledgeKeyChange(aliceContactId, acceptNewKey = true)
            assertEquals(VerificationStatus.UNVERIFIED, (accepted as ServiceResult.Success).value.verificationStatus)
            val rejected = service.acknowledgeKeyChange(aliceContactId, acceptNewKey = false)
            assertEquals(ContactRelation.BLOCKED, (rejected as ServiceResult.Success).value.relation)

            // 2. Blocked sender message is silently dropped with zero receipts and zero relays enqueued
            val envAlice = EnvelopeProcessor(crypto, aliceKs)
            val blockedSealed =
                envAlice.sealDirectMessage(
                    bobId.ed25519PublicKey,
                    bobId.x25519PublicKey,
                    bobId.keyId,
                    TextChatData("Blocked spam"),
                    clock.wallMs,
                )
            val blockedFrame =
                InboundFrame(
                    TransportId.BLE,
                    blockedSealed.wireFrames[0].toByteArray(),
                    PeerId("p1"),
                    0L,
                    clock.wallMs,
                )
            val outcome = service.router.onInboundFrame(blockedFrame)
            assertEquals(InboundOutcome.Dropped("BLOCKED_SENDER"), outcome)
            assertTrue(queueStore.listDueEntries(clock.wallMs + 10_000L).isEmpty())

            // 3. Panic wipe transitions WipeState -> Completed, invokes file wiper, and rejects future sends
            val wipe = service.requestPanicWipe()
            assertTrue(wipe is ServiceResult.Success)
            assertTrue(wipedFiles)
            assertEquals(WipeState.Completed, service.wipeState.value)
            assertFalse(bobKs.hasIdentity())
            assertEquals(
                ServiceResult.Failure(ServiceError.ServiceWiped),
                service.sendMessage(aliceContactId, "After wipe"),
            )
            assertTrue(msgStore.observeConversation(aliceId.ed25519PublicKey).first().isEmpty())
        }

    @Test
    fun `per-neighbor incomplete partial assembly cap bounds memory at 8`() =
        runTest {
            val clock = MutableTestClock()
            val senderKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val bobId = bobKs.getOrCreateIdentity()
            val msgStore = InMemoryMessageStore()
            val router =
                MeshRouter(
                    crypto = crypto,
                    clock = clock,
                    keyStore = bobKs,
                    messageStore = msgStore,
                    queueStore = InMemoryQueueStore(msgStore),
                    seenCache = InMemorySeenCache(),
                    contactStore = InMemoryContactStore(msgStore),
                    settingsStore = InMemorySettingsStore(),
                    transports = emptyList(),
                )
            val envBig = EnvelopeProcessor(crypto, senderKs)
            val incompressible = Bytes.copyOf(crypto.randomBytes(450)).toHexLower()
            var droppedByPartialCap = 0
            repeat(12) { idx ->
                clock.wallMs += 1_000L // advance so fragment rate limiter refills, isolating partial cap
                val multi =
                    envBig.sealDirectMessage(
                        bobId.ed25519PublicKey,
                        bobId.x25519PublicKey,
                        bobId.keyId,
                        TextChatData("msg-$idx-$incompressible"),
                        clock.wallMs,
                    )
                assertTrue(multi.wireFrames.size >= 2)
                val res =
                    router.onInboundFrame(
                        InboundFrame(
                            TransportId.BLE,
                            multi.wireFrames[0].toByteArray(),
                            PeerId("flooder"),
                            clock.wallMs,
                            clock.wallMs,
                        ),
                    )
                if (res == InboundOutcome.Dropped("MAX_INCOMPLETE_PER_NEIGHBOR")) {
                    droppedByPartialCap++
                }
            }
            assertTrue(droppedByPartialCap >= 1, "Neighbor exceeding 8 incomplete assemblies must be capped")
            assertEquals(
                ProtocolConstants.MAX_INCOMPLETE_PER_NEIGHBOR,
                msgStore.countActivePartialsForNeighbor("ble:flooder"),
            )
        }

    @Test
    fun `Phase 2 NFC NDEF contact payload stays under 1KB, interops with QR URI, and rejects invalid tags`() =
        runTest {
            val ks = InMemoryKeyStore(crypto)
            val id = ks.getOrCreateIdentity()
            val card =
                ContactCardData(
                    cardVersion = 1,
                    displayName = "Field Medic 01",
                    ed25519Pk = id.ed25519PublicKey,
                    x25519Pk = id.x25519PublicKey,
                    keyId = id.keyId,
                )

            val ndefBytes = NfcContactPayloadCodec.encodeContactNdef(crypto, card)
            assertTrue(ndefBytes.size <= NfcContactPayloadCodec.MAX_NFC_PAYLOAD_BYTES)
            assertTrue(ndefBytes.size < 256, "Standard contact NDEF should fit compact short NDEF record")

            // Static QR URI fallback equivalence
            assertEquals(ContactCardUriCodec.encodeUri(card), NfcContactPayloadCodec.extractContactUri(ndefBytes))
            assertEquals(card, NfcContactPayloadCodec.decodeAndValidateContactNdef(crypto, ndefBytes))

            // Reject oversized tag, corrupt NDEF header, and mismatched key_id
            assertThrows(IllegalArgumentException::class.java) {
                NfcContactPayloadCodec.decodeAndValidateContactNdef(
                    crypto,
                    ByteArray(NfcContactPayloadCodec.MAX_NFC_PAYLOAD_BYTES + 1),
                )
            }
            val badHeader = ndefBytes.copyOf().also { it[0] = 0x55 }
            assertThrows(IllegalArgumentException::class.java) {
                NfcContactPayloadCodec.decodeAndValidateContactNdef(crypto, badHeader)
            }
            val badKeyIdCard = card.copy(keyId = Bytes.copyOf(ByteArray(8) { 0xFF.toByte() }))
            assertThrows(IllegalArgumentException::class.java) {
                NfcContactPayloadCodec.encodeContactNdef(crypto, badKeyIdCard)
            }
        }

    @Test
    fun `Phase 3 fuzzing of Protobuf, LZ4, OMB, Fountain, TinyAudio, PublicRadio, NFC, and reassembly never crashes`() =
        runTest {
            val clock = MutableTestClock()
            val nowMs = clock.wallMs
            checkAll(100, Arb.byteArray(Arb.int(0..700), Arb.byte())) { raw ->
                assertControlledReject { ProtoCodec.decodeInnerMessage(raw) }
                assertControlledReject { PlaintextContainerCodec.unpack(raw) }
                assertControlledReject { OmbBundleCodec.importAndValidateBundle(crypto, raw, nowMs) }
                assertControlledReject { FountainFrame.decodeBytes(raw) }
                assertControlledReject { TinyAudioFrameCodec.decode(raw) }
                assertControlledReject { AmateurRadioPublicCodec.decodeAndVerify(crypto, raw) }
                assertControlledReject { NfcContactPayloadCodec.decodeAndValidateContactNdef(crypto, raw) }
            }

            // Randomized multi-fragment reassembly stress: shuffled, duplicated, and corrupted fragments
            val aliceKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val bobId = bobKs.getOrCreateIdentity()
            val msgStore = InMemoryMessageStore()
            val router =
                MeshRouter(
                    crypto = crypto,
                    clock = clock,
                    keyStore = bobKs,
                    messageStore = msgStore,
                    queueStore = InMemoryQueueStore(msgStore),
                    seenCache = InMemorySeenCache(),
                    contactStore = InMemoryContactStore(msgStore),
                    settingsStore = InMemorySettingsStore(),
                    transports = emptyList(),
                )
            val sealed =
                EnvelopeProcessor(crypto, aliceKs).sealDirectMessage(
                    bobId.ed25519PublicKey,
                    bobId.x25519PublicKey,
                    bobId.keyId,
                    TextChatData(Bytes.copyOf(crypto.randomBytes(600)).toHexLower()),
                    nowMs,
                )
            assertTrue(sealed.wireFrames.size >= 3)

            // Deliver fragment 2 first, duplicate fragment 2, inject conflicting fragment 2, then deliver 0 and 1
            val f2 = sealed.wireFrames[2].toByteArray()
            val f2Conflict = f2.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
            val f2Inbound = InboundFrame(TransportId.BLE, f2, PeerId("p"), 0L, nowMs)
            val f2ConflictInbound = InboundFrame(TransportId.BLE, f2Conflict, PeerId("p"), 0L, nowMs)
            assertEquals(InboundOutcome.PartialBuffered, router.onInboundFrame(f2Inbound))
            assertEquals(InboundOutcome.Duplicate, router.onInboundFrame(f2Inbound))
            assertEquals(InboundOutcome.ConflictFlagged, router.onInboundFrame(f2ConflictInbound))
            for (idx in (0 until sealed.wireFrames.size).filter { it != 2 }) {
                clock.wallMs += 2_000L
                router.onInboundFrame(
                    InboundFrame(
                        TransportId.BLE,
                        sealed.wireFrames[idx].toByteArray(),
                        PeerId("p"),
                        clock.wallMs,
                        clock.wallMs,
                    ),
                )
            }
            assertEquals(1, router.telemetry().messagesDelivered)
            assertEquals(1, router.telemetry().conflictingFragmentsDetected)
            assertEquals(0, msgStore.countTotalActivePartials())
        }

    private inline fun assertControlledReject(block: () -> Unit) {
        try {
            block()
        } catch (_: ProtocolException) {
            // Expected controlled protocol rejection
        } catch (_: IllegalArgumentException) {
            // Expected controlled structural/crypto rejection
        } catch (_: EncryptedPayloadForbiddenInPublicModeException) {
            // Expected public-mode regulatory rejection
        }
    }
}
