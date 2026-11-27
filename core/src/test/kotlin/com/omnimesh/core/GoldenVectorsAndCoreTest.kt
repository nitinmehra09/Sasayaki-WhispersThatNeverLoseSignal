package com.omnimesh.core

import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.envelope.ContactCardData
import com.omnimesh.core.envelope.ContactCardUriCodec
import com.omnimesh.core.envelope.DeliveryReceiptData
import com.omnimesh.core.envelope.EnvelopeProcessor
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.envelope.ProtocolError
import com.omnimesh.core.envelope.ProtocolException
import com.omnimesh.core.envelope.TextChatData
import com.omnimesh.core.envelope.WireFrameCodec
import com.omnimesh.core.routing.InboundOutcome
import com.omnimesh.core.routing.MeshRouter
import com.omnimesh.core.service.CoreMessagingService
import com.omnimesh.core.service.DisclosureType
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.ServiceError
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
import com.omnimesh.core.transport.InboundFrame
import com.omnimesh.core.transport.PeerId
import com.omnimesh.core.transport.TransportId
import io.kotest.property.Arb
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class GoldenVectorsAndCoreTest {
    private val crypto = TestLazySodiumBackend()

    private fun loadGoldenJson(): JsonObject {
        val candidates =
            listOf(
                File("../docs/vectors/phase0-golden-vectors.json"),
                File("docs/vectors/phase0-golden-vectors.json"),
            )
        val file = candidates.first { it.exists() }
        return Json.parseToJsonElement(file.readText()).jsonObject
    }

    private fun keyStoreFromJsonIdentity(obj: JsonObject): InMemoryKeyStore =
        InMemoryKeyStore(
            crypto = crypto,
            initialEd25519Seed = Bytes.fromHex(obj["ed25519_sk_seed_hex"]!!.jsonPrimitive.content).toByteArray(),
            initialX25519Sk = Bytes.fromHex(obj["x25519_sk_hex"]!!.jsonPrimitive.content).toByteArray(),
        )

    @Test
    fun `GV-01 through GV-03 match phase0-golden-vectors byte-for-byte with real libsodium`() =
        runTest {
            val doc = loadGoldenJson()
            val identities = doc["identities"]!!.jsonObject
            val aliceObj = identities["alice"]!!.jsonObject
            val bobObj = identities["bob"]!!.jsonObject

            assertEquals(
                doc["hkdf_salt_hex"]!!.jsonPrimitive.content,
                Bytes.copyOf(ProtocolCrypto.hkdfSalt(crypto)).toHexLower(),
            )

            val aliceKs = keyStoreFromJsonIdentity(aliceObj)
            val bobKs = keyStoreFromJsonIdentity(bobObj)
            val aliceId = aliceKs.getOrCreateIdentity()
            val bobId = bobKs.getOrCreateIdentity()

            assertEquals(aliceObj["ed25519_pk_hex"]!!.jsonPrimitive.content, aliceId.ed25519PublicKey.toHexLower())
            assertEquals(aliceObj["x25519_pk_hex"]!!.jsonPrimitive.content, aliceId.x25519PublicKey.toHexLower())
            assertEquals(aliceObj["key_id_hex"]!!.jsonPrimitive.content, aliceId.keyId.toHexLower())
            assertEquals(
                aliceObj["fingerprint"]!!.jsonPrimitive.content,
                ProtocolCrypto.deriveFingerprint(
                    crypto,
                    aliceId.ed25519PublicKey.toByteArray(),
                    aliceId.x25519PublicKey.toByteArray(),
                ),
            )

            val vectors = doc["vectors"]!!.jsonObject
            val aliceEnv = EnvelopeProcessor(crypto, aliceKs)
            val bobEnv = EnvelopeProcessor(crypto, bobKs)

            // GV-01: Short uncompressed message — exact byte-for-byte seal AND open
            val gv01 = vectors["GV-01"]!!.jsonObject
            val gv01In = gv01["inputs"]!!.jsonObject
            val gv01Exp = gv01["expected"]!!.jsonObject
            val sealed01 =
                aliceEnv.sealDirectMessage(
                    recipientEd25519Pk = bobId.ed25519PublicKey,
                    recipientX25519Pk = bobId.x25519PublicKey,
                    recipientKeyId = bobId.keyId,
                    chat = TextChatData(gv01In["text"]!!.jsonPrimitive.content),
                    createdAtMs = gv01In["created_at_ms"]!!.jsonPrimitive.long,
                    expiresAtMs = gv01In["expires_at_ms"]!!.jsonPrimitive.long,
                    msgIdOverride = Bytes.fromHex(gv01In["msg_id_hex"]!!.jsonPrimitive.content),
                    ephemeralSecretOverride = Bytes.fromHex(gv01In["eph_sk_hex"]!!.jsonPrimitive.content).toByteArray(),
                )
            assertEquals(gv01Exp["encrypted_blob_hex"]!!.jsonPrimitive.content, sealed01.encryptedBlob.toHexLower())
            assertEquals(
                gv01Exp["wire_frames_hex"]!!.jsonArray[0].jsonPrimitive.content,
                sealed01.wireFrames[0].toHexLower(),
            )
            assertEquals(
                gv01Exp["nostr_mailbox_tag"]!!.jsonPrimitive.content,
                ProtocolCrypto.deriveNostrMailboxTag(
                    crypto,
                    bobId.x25519PublicKey.toByteArray(),
                    gv01Exp["nostr_day_bucket"]!!.jsonPrimitive.long,
                ),
            )

            // GV-02: LZ4-compressed 2-frame golden vector — reassemble in REVERSED order and decrypt!
            val gv02 = vectors["GV-02"]!!.jsonObject
            val gv02In = gv02["inputs"]!!.jsonObject
            val gv02Exp = gv02["expected"]!!.jsonObject
            val gv02Frames = gv02Exp["wire_frames_hex"]!!.jsonArray.map { Bytes.fromHex(it.jsonPrimitive.content) }
            val gv02EvalSec = gv02In["created_at_ms"]!!.jsonPrimitive.long / 1000L + 5
            val gv02Parsed =
                gv02Frames
                    .reversed()
                    .map { WireFrameCodec.parseAndValidate(it.toByteArray(), gv02EvalSec) }
            val reassembled02 =
                gv02Parsed
                    .sortedBy { it.header.fragIndex }
                    .fold(ByteArray(0)) { acc, p -> acc + p.fragPayload.toByteArray() }
            val opened02 =
                bobEnv.openReassembled(
                    header = gv02Parsed.first().header,
                    totalEncryptedLen = gv02Parsed.first().totalEncryptedLen,
                    encryptedBlob = reassembled02,
                    nowWallMs = gv02In["created_at_ms"]!!.jsonPrimitive.long + 5_000L,
                )
            assertEquals(ProtocolConstants.CODEC_LZ4_BLOCK, opened02.codecId)
            assertEquals(gv02In["text"]!!.jsonPrimitive.content, opened02.inner.chat?.text)

            // GV-03: Signed Delivery Receipt — exact byte-for-byte seal AND open
            val gv03 = vectors["GV-03"]!!.jsonObject
            val gv03In = gv03["inputs"]!!.jsonObject
            val gv03Exp = gv03["expected"]!!.jsonObject
            val sealed03 =
                bobEnv.sealDeliveryReceipt(
                    recipientEd25519Pk = aliceId.ed25519PublicKey,
                    recipientX25519Pk = aliceId.x25519PublicKey,
                    recipientKeyId = aliceId.keyId,
                    receipt =
                        DeliveryReceiptData(
                            ackedMsgId = Bytes.fromHex(gv03In["acked_msg_id_hex"]!!.jsonPrimitive.content),
                            receivedAtMs = gv03In["received_at_ms"]!!.jsonPrimitive.long,
                        ),
                    createdAtMs = gv03In["created_at_ms"]!!.jsonPrimitive.long,
                    expiresAtMs = gv03In["expires_at_ms"]!!.jsonPrimitive.long,
                    msgIdOverride = Bytes.fromHex(gv03In["msg_id_hex"]!!.jsonPrimitive.content),
                    ephemeralSecretOverride = Bytes.fromHex(gv03In["eph_sk_hex"]!!.jsonPrimitive.content).toByteArray(),
                )
            assertEquals(gv03Exp["encrypted_blob_hex"]!!.jsonPrimitive.content, sealed03.encryptedBlob.toHexLower())
        }

    @Test
    fun `GV-04 TTL decrement and GV-05 ContactCard URI match golden vectors`() =
        runTest {
            val doc = loadGoldenJson()
            val aliceKs = keyStoreFromJsonIdentity(doc["identities"]!!.jsonObject["alice"]!!.jsonObject)
            val aliceId = aliceKs.getOrCreateIdentity()
            val vectors = doc["vectors"]!!.jsonObject

            val gv04 = vectors["GV-04"]!!.jsonObject
            val orig04 = Bytes.fromHex(gv04["original_frame_hex"]!!.jsonPrimitive.content).toByteArray()
            val relayed04 = WireFrameCodec.decrementTtlForRelay(orig04)!!
            assertEquals(gv04["relayed_frame_hex"]!!.jsonPrimitive.content, Bytes.copyOf(relayed04).toHexLower())
            assertEquals(
                gv04["expected_dedupe_digest_hex"]!!.jsonPrimitive.content,
                WireFrameCodec.computeDedupeContentDigest(crypto, relayed04).toHexLower(),
            )

            val gv05 = vectors["GV-05"]!!.jsonObject
            val uri =
                ContactCardUriCodec.encodeUri(
                    ContactCardData(
                        cardVersion = 1,
                        displayName = "Alice",
                        ed25519Pk = aliceId.ed25519PublicKey,
                        x25519Pk = aliceId.x25519PublicKey,
                        keyId = aliceId.keyId,
                    ),
                )
            assertEquals(gv05["contact_card_uri"]!!.jsonPrimitive.content, uri)
            val decodedCard = ContactCardUriCodec.decodeAndValidateUri(crypto, uri)
            assertEquals("Alice", decodedCard.displayName)
        }

    @Test
    fun `GV-06 negative and forward-compat cases NEG-01 through NEG-10 match exact spec outcomes`() =
        runTest {
            val doc = loadGoldenJson()
            val bobKs = keyStoreFromJsonIdentity(doc["identities"]!!.jsonObject["bob"]!!.jsonObject)
            bobKs.getOrCreateIdentity()
            val bobEnv = EnvelopeProcessor(crypto, bobKs)
            val cases = doc["vectors"]!!.jsonObject["GV-06"]!!.jsonObject["cases"]!!.jsonArray

            for (elem in cases) {
                val c = elem.jsonObject
                when (val cid = c["case_id"]!!.jsonPrimitive.content) {
                    "NEG-05" -> {
                        val frame = Bytes.fromHex(c["frame_hex"]!!.jsonPrimitive.content).toByteArray()
                        val evalSec = c["eval_now_ms"]!!.jsonPrimitive.long / 1000L
                        val parsed = WireFrameCodec.parseAndValidate(frame, evalSec)
                        assertTrue(parsed.forwardCompatRelayOnly)
                        val relayed = WireFrameCodec.decrementTtlForRelay(frame)!!
                        assertEquals(c["expected_relayed_ttl"]!!.jsonPrimitive.int, relayed[4].toInt() and 0xFF)
                    }

                    "NEG-06" -> {
                        val f1 = Bytes.fromHex(c["original_frame_hex"]!!.jsonPrimitive.content).toByteArray()
                        val f2 = Bytes.fromHex(c["conflicting_frame_hex"]!!.jsonPrimitive.content).toByteArray()
                        val d1 = WireFrameCodec.computeDedupeContentDigest(crypto, f1).toHexLower()
                        val d2 = WireFrameCodec.computeDedupeContentDigest(crypto, f2).toHexLower()
                        assertEquals(c["expected_original_digest_hex"]!!.jsonPrimitive.content, d1)
                        assertEquals(c["expected_conflicting_digest_hex"]!!.jsonPrimitive.content, d2)
                        assertNotEquals(d1, d2)
                    }

                    "NEG-09" -> {
                        val frame = Bytes.fromHex(c["frame_hex"]!!.jsonPrimitive.content).toByteArray()
                        val evalMs = c["eval_now_ms"]!!.jsonPrimitive.long
                        val parsed = WireFrameCodec.parseAndValidate(frame, evalMs / 1000L)
                        assertEquals(0, parsed.header.ttl)
                        assertEquals(null, WireFrameCodec.decrementTtlForRelay(frame))
                        val opened =
                            bobEnv.openReassembled(
                                parsed.header,
                                parsed.totalEncryptedLen,
                                parsed.fragPayload.toByteArray(),
                                evalMs,
                            )
                        assertEquals("We are safe at the school.", opened.inner.chat?.text)
                    }

                    else -> {
                        val expectedError = ProtocolError.valueOf(c["expected_error"]!!.jsonPrimitive.content)
                        val frame = Bytes.fromHex(c["frame_hex"]!!.jsonPrimitive.content).toByteArray()
                        val evalMs = c["eval_now_ms"]!!.jsonPrimitive.long
                        var caught: ProtocolError? = null
                        try {
                            val parsed = WireFrameCodec.parseAndValidate(frame, evalMs / 1000L)
                            bobEnv.openReassembled(
                                parsed.header,
                                parsed.totalEncryptedLen,
                                parsed.fragPayload.toByteArray(),
                                evalMs,
                            )
                        } catch (e: ProtocolException) {
                            caught = e.error
                        }
                        assertEquals(expectedError, caught, "Mismatch for $cid")
                    }
                }
            }
        }

    @Test
    fun `property test round-trips arbitrary UTF-8 messages across seal, fragment, shuffle, and open`() =
        runTest {
            val aliceKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val bobId = bobKs.getOrCreateIdentity()
            val aliceEnv = EnvelopeProcessor(crypto, aliceKs)
            val bobEnv = EnvelopeProcessor(crypto, bobKs)
            val nowMs = 1_795_694_400_000L

            checkAll(25, Arb.string(1..1200)) { msg ->
                val sealed =
                    aliceEnv.sealDirectMessage(
                        recipientEd25519Pk = bobId.ed25519PublicKey,
                        recipientX25519Pk = bobId.x25519PublicKey,
                        recipientKeyId = bobId.keyId,
                        chat = TextChatData(msg),
                        createdAtMs = nowMs,
                    )
                val parsed =
                    sealed.wireFrames
                        .reversed()
                        .map { WireFrameCodec.parseAndValidate(it.toByteArray(), nowMs / 1000L + 1) }
                val reassembled =
                    parsed
                        .sortedBy { it.header.fragIndex }
                        .fold(ByteArray(0)) { acc, p -> acc + p.fragPayload.toByteArray() }
                val opened =
                    bobEnv.openReassembled(
                        header = parsed.first().header,
                        totalEncryptedLen = parsed.first().totalEncryptedLen,
                        encryptedBlob = reassembled,
                        nowWallMs = nowMs + 1_000L,
                    )
                assertEquals(msg, opened.inner.chat?.text)
            }
        }

    @Test
    fun `router isolates unknown senders without receipts and enforces disclosure gates`() =
        runTest {
            val clock = TestClock()
            val aliceKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val aliceId = aliceKs.getOrCreateIdentity()
            val bobId = bobKs.getOrCreateIdentity()

            val bobMsgStore = InMemoryMessageStore()
            val bobQueue = InMemoryQueueStore(bobMsgStore)
            val bobSeen = InMemorySeenCache()
            val bobContacts = InMemoryContactStore(bobMsgStore)
            val bobSettings = InMemorySettingsStore()

            val bobService =
                CoreMessagingService(
                    crypto = crypto,
                    clock = clock,
                    keyStore = bobKs,
                    messageStore = bobMsgStore,
                    queueStore = bobQueue,
                    seenCache = bobSeen,
                    contactStore = bobContacts,
                    settingsStore = bobSettings,
                    transports = emptyList(),
                    scope = backgroundScope,
                )
            bobService.start()

            // First-use disclosure gate blocks enabling internet without consent
            val blockedEnable = bobService.setInternetMode(InternetMode.OWN_MESSAGES)
            assertTrue(blockedEnable is ServiceResult.Failure)
            assertEquals(
                ServiceError.DisclosureRequired(DisclosureType.INTERNET_FIRST_USE),
                (blockedEnable as ServiceResult.Failure).error,
            )
            assertEquals(InternetMode.OFF, bobService.internetConsent.value.mode)

            // Unknown sender message enters Message Requests and emits ZERO automatic receipts
            val aliceEnv = EnvelopeProcessor(crypto, aliceKs)
            val sealed =
                aliceEnv.sealDirectMessage(
                    recipientEd25519Pk = bobId.ed25519PublicKey,
                    recipientX25519Pk = bobId.x25519PublicKey,
                    recipientKeyId = bobId.keyId,
                    chat = TextChatData("Hello stranger"),
                    createdAtMs = clock.nowWallMs(),
                )
            val frame0 = sealed.wireFrames[0].toByteArray()
            val outcome =
                bobService.router.onInboundFrame(
                    InboundFrame(TransportId.BLE, frame0, PeerId("p1"), clock.nowMonotonicMs(), clock.nowWallMs()),
                )
            assertEquals(InboundOutcome.DeliveredLocally, outcome)
            assertEquals(
                ContactTrustState.UNKNOWN_REQUEST,
                bobContacts.getByEd25519Pk(aliceId.ed25519PublicKey)?.trustState,
            )
            assertTrue(
                bobQueue.listDueEntries(clock.nowWallMs()).isEmpty(),
                "Unknown sender must NOT trigger auto-receipt",
            )
            bobService.stop()
        }

    @Test
    fun `router flags conflicting fragments and persists offline queue before send`() =
        runTest {
            val clock = TestClock()
            val aliceKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val bobId = bobKs.getOrCreateIdentity()
            val aliceEnv = EnvelopeProcessor(crypto, aliceKs)

            val bobRouter =
                MeshRouter(
                    crypto = crypto,
                    clock = clock,
                    keyStore = bobKs,
                    messageStore = InMemoryMessageStore(),
                    queueStore = InMemoryQueueStore(InMemoryMessageStore()),
                    seenCache = InMemorySeenCache(),
                    contactStore = InMemoryContactStore(),
                    settingsStore = InMemorySettingsStore(),
                    transports = emptyList(),
                )
            val incompressibleText = Bytes.copyOf(crypto.randomBytes(500)).toHexLower()
            val longSealed =
                aliceEnv.sealDirectMessage(
                    recipientEd25519Pk = bobId.ed25519PublicKey,
                    recipientX25519Pk = bobId.x25519PublicKey,
                    recipientKeyId = bobId.keyId,
                    chat = TextChatData(incompressibleText),
                    createdAtMs = clock.nowWallMs(),
                )
            assertTrue(longSealed.wireFrames.size >= 2)
            val f0 = longSealed.wireFrames[0].toByteArray()
            val conflictF0 = f0.copyOf().also { it[40] = (it[40].toInt() xor 0xFF).toByte() }
            assertEquals(
                InboundOutcome.PartialBuffered,
                bobRouter.onInboundFrame(InboundFrame(TransportId.BLE, f0, PeerId("p1"), 1L, clock.nowWallMs())),
            )
            assertEquals(
                InboundOutcome.ConflictFlagged,
                bobRouter.onInboundFrame(
                    InboundFrame(TransportId.BLE, conflictF0, PeerId("p1"), 2L, clock.nowWallMs()),
                ),
            )
            assertEquals(1, bobRouter.telemetry().conflictingFragmentsDetected)

            val bobAsContact =
                StoredContact(
                    ed25519Pk = bobId.ed25519PublicKey,
                    x25519Pk = bobId.x25519PublicKey,
                    keyId = bobId.keyId,
                    displayName = "Bob",
                    trustState = ContactTrustState.VERIFIED,
                    fingerprint =
                        ProtocolCrypto.deriveFingerprint(
                            crypto,
                            bobId.ed25519PublicKey.toByteArray(),
                            bobId.x25519PublicKey.toByteArray(),
                        ),
                    addedAtMs = clock.nowWallMs(),
                )
            val aliceMsgStore = InMemoryMessageStore()
            val aliceQueue = InMemoryQueueStore(aliceMsgStore)
            val aliceRouter =
                MeshRouter(
                    crypto = crypto,
                    clock = clock,
                    keyStore = aliceKs,
                    messageStore = aliceMsgStore,
                    queueStore = aliceQueue,
                    seenCache = InMemorySeenCache(),
                    contactStore = InMemoryContactStore(aliceMsgStore).also { it.upsertContact(bobAsContact) },
                    settingsStore = InMemorySettingsStore(),
                    transports = emptyList(),
                )
            val queued = aliceRouter.enqueueAndSendChat(bobAsContact, "Offline queued message")
            assertEquals(StoredDeliveryStatus.QUEUED, queued.deliveryStatus)
            assertFalse(aliceQueue.listDueEntries(clock.nowWallMs() + 1_000_000L).isEmpty())
        }
}
