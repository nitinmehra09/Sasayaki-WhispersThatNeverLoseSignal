package com.omnimesh.core

import com.omnimesh.core.bundle.OmbBundleCodec
import com.omnimesh.core.chunking.LargeTransferPolicy
import com.omnimesh.core.chunking.ResumableChunkReceiver
import com.omnimesh.core.chunking.ResumableChunkSplitter
import com.omnimesh.core.compact.LoraNarrowLinkProfile
import com.omnimesh.core.compact.LoraRegionProfile
import com.omnimesh.core.compact.TinyAudioFrame
import com.omnimesh.core.compact.TinyAudioFrameCodec
import com.omnimesh.core.compact.TinyAudioFrameType
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.envelope.EnvelopeProcessor
import com.omnimesh.core.envelope.ProtocolException
import com.omnimesh.core.envelope.TextChatData
import com.omnimesh.core.envelope.WireFrameCodec
import com.omnimesh.core.fountain.FountainFrame
import com.omnimesh.core.fountain.LtFountainDecoder
import com.omnimesh.core.fountain.LtFountainEncoder
import com.omnimesh.core.noise.NoiseXxHandshake
import com.omnimesh.core.publicmode.AmateurRadioPublicCodec
import com.omnimesh.core.publicmode.EncryptedPayloadForbiddenInPublicModeException
import com.omnimesh.core.rotation.KeyRotationManager
import com.omnimesh.core.rotation.KeyRotationResult
import com.omnimesh.core.routing.SprayAndWaitBudget
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactTrustState
import com.omnimesh.core.store.InMemoryContactStore
import com.omnimesh.core.store.InMemoryKeyStore
import com.omnimesh.core.store.StoredContact
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Phases2To8CoreTest {
    private val crypto = TestLazySodiumBackend()
    private val nowMs = 1_795_694_400_000L

    @Test
    fun `Phase 2 signed omb bundle exports, validates, deduplicates, and rejects tampering`() =
        runTest {
            val aliceKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val bobId = bobKs.getOrCreateIdentity()
            val env = EnvelopeProcessor(crypto, aliceKs)
            val sealed =
                env.sealDirectMessage(
                    bobId.ed25519PublicKey,
                    bobId.x25519PublicKey,
                    bobId.keyId,
                    TextChatData("USB sneakernet payload"),
                    createdAtMs = nowMs,
                )
            val duplicatedFrames = sealed.wireFrames + sealed.wireFrames // duplicate entry
            val bundleBytes = OmbBundleCodec.exportSignedBundle(crypto, aliceKs, duplicatedFrames, nowMs)
            val imported = OmbBundleCodec.importAndValidateBundle(crypto, bundleBytes, nowMs + 60_000L)
            assertEquals(sealed.wireFrames.size, imported.frames.size, "Duplicate frames in .omb must deduplicate")

            // Flip 1 byte inside bundle -> signature rejection
            val tampered = bundleBytes.copyOf().also { it[10] = (it[10].toInt() xor 0x01).toByte() }
            assertThrows(IllegalArgumentException::class.java) {
                OmbBundleCodec.importAndValidateBundle(crypto, tampered, nowMs + 60_000L)
            }
        }

    @Test
    fun `Phase 2 LT fountain code recovers 2KB animated QR transfer even when 35 percent of frames drop`() {
        val original = crypto.randomBytes(2048)
        val encoder = LtFountainEncoder(crypto, original, blockSize = 350)
        val decoder = LtFountainDecoder(crypto)

        var recovered: ByteArray? = null
        var idx = 0
        while (recovered == null && idx < 80) {
            val encoded = encoder.generateFrame(idx).encodeBytes()
            // Deliberately drop every 3rd frame (including systematic blocks 0, 3, 6!)
            if (idx % 3 != 0) {
                val decodedFrame = FountainFrame.decodeBytes(encoded)
                recovered = decoder.addFrame(decodedFrame)
            }
            idx++
        }
        assertNotNull(recovered, "Fountain decoder must recover 2KB payload despite dropped frames")
        assertArrayEquals(original, recovered)
        assertEquals(1.0, decoder.progress())
    }

    @Test
    fun `Phase 3 resumable chunks, large-transfer policy, spray-and-wait, and Noise XX handshake work end to end`() {
        // Large-transfer fast-path policy
        assertTrue(LargeTransferPolicy.isEligibleForLargeTransfer(TransportKind.WIFI, InternetMode.OFF))
        assertFalse(LargeTransferPolicy.isEligibleForLargeTransfer(TransportKind.BLE, InternetMode.OWN_MESSAGES))
        assertFalse(LargeTransferPolicy.isEligibleForLargeTransfer(TransportKind.INTERNET_NOSTR, InternetMode.OFF))
        assertTrue(
            LargeTransferPolicy.isEligibleForLargeTransfer(
                TransportKind.INTERNET_NOSTR,
                InternetMode.OWN_MESSAGES,
                false,
            ),
        )
        assertFalse(
            LargeTransferPolicy.isEligibleForLargeTransfer(
                TransportKind.INTERNET_NOSTR,
                InternetMode.OWN_MESSAGES,
                true,
            ),
        )

        // Resumable chunking with missing chunk recovery & corruption rejection
        val imageBytes = crypto.randomBytes(50_000)
        val (manifest, chunks) =
            ResumableChunkSplitter(crypto, chunkSize = 16_384)
                .createManifestAndChunks("photo.jpg", "image/jpeg", imageBytes)
        val receiver = ResumableChunkReceiver(crypto, manifest)
        assertTrue(receiver.acceptChunk(0, chunks[0].toByteArray()))
        assertFalse(receiver.acceptChunk(1, ByteArray(chunks[1].size) { 0x00 })) // corrupt chunk rejected
        assertEquals(listOf(1, 2, 3), receiver.missingChunkIndices())
        for (missing in receiver.missingChunkIndices()) {
            assertTrue(receiver.acceptChunk(missing, chunks[missing].toByteArray()))
        }
        assertArrayEquals(imageBytes, receiver.assembleIfComplete())

        // Binary Spray-and-Wait budget
        val budget = SprayAndWaitBudget(initialCopies = 6)
        val msgId = Bytes.copyOf(ByteArray(16) { 0x11 })
        budget.registerMessage(msgId, copies = 6)
        assertEquals(3, budget.allocateForRelayHandoff(msgId)) // 6 -> handoff 3, keep 3
        assertEquals(1, budget.allocateForRelayHandoff(msgId)) // 3 -> handoff 1, keep 2
        assertEquals(1, budget.allocateForRelayHandoff(msgId)) // 2 -> handoff 1, keep 1
        assertEquals(0, budget.allocateForRelayHandoff(msgId)) // 1 -> wait phase (direct only!)

        // Noise_XX_25519_ChaChaPoly_SHA256 live direct link handshake + bidirectional encryption
        val aliceStatic = crypto.x25519GenerateKeyPair()
        val bobStatic = crypto.x25519GenerateKeyPair()
        val initHs = NoiseXxHandshake(crypto, initiator = true, aliceStatic.privateKey, aliceStatic.publicKey)
        val respHs = NoiseXxHandshake(crypto, initiator = false, bobStatic.privateKey, bobStatic.publicKey)

        val m1 = initHs.writeMessage("hi".toByteArray())
        assertArrayEquals("hi".toByteArray(), respHs.readMessage(m1))
        val m2 = respHs.writeMessage("hello".toByteArray())
        assertArrayEquals("hello".toByteArray(), initHs.readMessage(m2))
        val m3 = initHs.writeMessage("ready".toByteArray())
        assertArrayEquals("ready".toByteArray(), respHs.readMessage(m3))

        val initSession = initHs.split()
        val respSession = respHs.split()
        assertEquals(initSession.handshakeHash, respSession.handshakeHash)
        assertEquals(Bytes.copyOf(bobStatic.publicKey), initSession.remoteStaticPublicKey)
        assertEquals(Bytes.copyOf(aliceStatic.publicKey), respSession.remoteStaticPublicKey)

        val ct = initSession.sendCipher.encryptWithAd(ByteArray(0), "live wifi frame".toByteArray())
        assertArrayEquals("live wifi frame".toByteArray(), respSession.recvCipher.decryptWithAd(ByteArray(0), ct))
        val tamperedCt = ct.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull(respSession.recvCipher.decryptWithAd(ByteArray(0), tamperedCt))
        initSession.destroy()
        respSession.destroy()
    }

    @Test
    fun `Phase 3 wire parser fuzz test never throws uncaught exceptions on arbitrary inputs`() =
        runTest {
            checkAll(100, Arb.byteArray(Arb.int(0..600), Arb.byte())) { fuzzBytes ->
                try {
                    WireFrameCodec.parseAndValidate(fuzzBytes, nowMs / 1000L)
                } catch (_: ProtocolException) {
                    // Expected controlled rejection
                }
            }
        }

    @Test
    fun `Phase 4 ultrasonic tiny frame and Phase 5 LoRa 200B narrow-link profile enforce bounds`() {
        val tiny =
            TinyAudioFrame(
                type = TinyAudioFrameType.FINGERPRINT,
                shortMsgId = Bytes.copyOf(byteArrayOf(1, 2, 3, 4)),
                payload = Bytes.copyOf("FEED5-6C687-2254E".toByteArray()),
            )
        val encoded = TinyAudioFrameCodec.encode(tiny)
        assertTrue(encoded.size <= TinyAudioFrame.MAX_FRAME_BYTES)
        assertEquals(tiny, TinyAudioFrameCodec.decode(encoded))
        assertThrows(IllegalArgumentException::class.java) {
            TinyAudioFrameCodec.decode(encoded.copyOf().also { it[5] = (it[5].toInt() xor 0xFF).toByte() })
        }

        // Phase 5 LoRa 200B fragmentation & 3-hop TTL limit
        val blob = ByteArray(376) { it.toByte() }
        val loraMsgId = Bytes.copyOf(ByteArray(16) { 9 })
        val loraFrames = LoraNarrowLinkProfile.fragmentForLora(loraMsgId, 1, nowMs / 1000L + 3600, blob)
        assertTrue(loraFrames.all { it.size <= LoraNarrowLinkProfile.LORA_MAX_FRAME_BYTES })
        assertTrue(loraFrames.all { (it[4].toInt() and 0xFF) == LoraNarrowLinkProfile.LORA_MAX_HOPS })
        val clamped = LoraNarrowLinkProfile.clampTtlForLoraRelay(loraFrames[0])!!
        assertEquals(2, clamped[4].toInt() and 0xFF)
        assertTrue(LoraNarrowLinkProfile.allowsAirtime(LoraRegionProfile.IN_865, 10_000L, 1_000L))
        assertFalse(LoraNarrowLinkProfile.allowsAirtime(LoraRegionProfile.IN_865, 35_500L, 1_000L))
    }

    @Test
    fun `Phase 6 amateur radio public mode verifies signed plaintext and strictly rejects encrypted payloads`() =
        runTest {
            val aliceKs = InMemoryKeyStore(crypto)
            val bobKs = InMemoryKeyStore(crypto)
            val bobId = bobKs.getOrCreateIdentity()

            val publicFrame =
                AmateurRadioPublicCodec.createAndSign(
                    crypto,
                    aliceKs,
                    "VU2OMN",
                    "CQ CQ OmniMesh Flood Shelter Open",
                    nowMs,
                )
            val verified = AmateurRadioPublicCodec.decodeAndVerify(crypto, publicFrame)
            assertEquals("VU2OMN", verified.callsign)
            assertEquals("CQ CQ OmniMesh Flood Shelter Open", verified.plaintext)

            // Reject invalid callsign
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking {
                    AmateurRadioPublicCodec.createAndSign(crypto, aliceKs, "!!", "Invalid callsign", nowMs)
                }
            }

            // HARD POLICY BOUNDARY: encrypted Phase 1 frame MUST be rejected by public amateur-radio adapter!
            val encrypted =
                EnvelopeProcessor(crypto, aliceKs)
                    .sealDirectMessage(
                        bobId.ed25519PublicKey,
                        bobId.x25519PublicKey,
                        bobId.keyId,
                        TextChatData("Secret"),
                        nowMs,
                    )
            assertThrows(EncryptedPayloadForbiddenInPublicModeException::class.java) {
                AmateurRadioPublicCodec.decodeAndVerify(crypto, encrypted.wireFrames[0].toByteArray())
            }
        }

    @Test
    fun `Phase 8 key rotation auto-accepts old-key transition and preserves grace decryption`() =
        runTest {
            val oldEd = crypto.ed25519GenerateKeyPair()
            val oldX = crypto.x25519GenerateKeyPair()
            val oldKeyId = ProtocolCrypto.deriveKeyId(crypto, oldEd.publicKey, oldX.publicKey)

            val newEd = crypto.ed25519GenerateKeyPair()
            val newX = crypto.x25519GenerateKeyPair()

            val contactStore = InMemoryContactStore()
            val oldFp = ProtocolCrypto.deriveFingerprint(crypto, oldEd.publicKey, oldX.publicKey)
            contactStore.upsertContact(
                StoredContact(
                    ed25519Pk = Bytes.copyOf(oldEd.publicKey),
                    x25519Pk = Bytes.copyOf(oldX.publicKey),
                    keyId = oldKeyId,
                    displayName = "Alice",
                    trustState = ContactTrustState.VERIFIED,
                    fingerprint = oldFp,
                    addedAtMs = nowMs,
                    verifiedAtMs = nowMs,
                ),
            )

            val stmt =
                KeyRotationManager.createSignedStatement(
                    crypto = crypto,
                    oldEd25519Seed = oldEd.privateKey,
                    oldKeyId = oldKeyId,
                    newEd25519Seed = newEd.privateKey,
                    newX25519Pk = Bytes.copyOf(newX.publicKey),
                    issuedAtMs = nowMs,
                    expiresAtMs = nowMs + 86_400_000L,
                )

            // Forged statement is rejected
            val forged = stmt.copy(oldKeySignature = Bytes.copyOf(ByteArray(64) { 0xFF.toByte() }))
            val forgedRes = KeyRotationManager.applyRotation(crypto, contactStore, forged, nowMs + 1_000L)
            assertTrue(forgedRes is KeyRotationResult.Rejected)

            // Valid statement auto-accepts and preserves VERIFIED
            val result = KeyRotationManager.applyRotation(crypto, contactStore, stmt, nowMs + 1_000L)
            assertTrue(result is KeyRotationResult.AutoAcceptedVerified)
            val rotatedContact = contactStore.getByEd25519Pk(Bytes.copyOf(newEd.publicKey))
            assertNotNull(rotatedContact)
            assertEquals(ContactTrustState.VERIFIED, rotatedContact!!.trustState)
            assertEquals(oldKeyId, rotatedContact.previousKeyId)

            // Local KeyStore rotation preserves retired X25519 key for grace-period decryption
            val ks = InMemoryKeyStore(crypto, oldEd.privateKey, oldX.privateKey)
            ks.getOrCreateIdentity()
            val (before, after) = ks.rotateIdentity()
            assertEquals(oldKeyId, before.keyId)
            assertTrue(ks.listDecryptionKeys().any { it.keyId == before.keyId && !it.isPrimary })
            assertTrue(ks.listDecryptionKeys().any { it.keyId == after.keyId && it.isPrimary })
        }
}
