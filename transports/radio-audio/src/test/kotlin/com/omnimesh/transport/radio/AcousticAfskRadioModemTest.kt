package com.omnimesh.transport.radio

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyPairBytes
import com.omnimesh.core.publicmode.AmateurRadioPublicCodec
import com.omnimesh.core.publicmode.EncryptedPayloadForbiddenInPublicModeException
import com.omnimesh.core.store.InMemoryKeyStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.random.Random

private class RadioTestCryptoStub : CryptoBackend {
    private val rng = SecureRandom()

    override fun randomBytes(size: Int): ByteArray = ByteArray(size).also { rng.nextBytes(it) }

    override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    override fun hmacSha256(
        key32: ByteArray,
        message: ByteArray,
    ): ByteArray = sha256(key32 + message)

    override fun ed25519GenerateKeyPair(): KeyPairBytes {
        val seed = randomBytes(32)
        return KeyPairBytes(ed25519PublicFromSeed(seed), seed)
    }

    override fun ed25519PublicFromSeed(seed32: ByteArray): ByteArray = sha256(byteArrayOf(0x01) + seed32)

    override fun ed25519SignDetached(
        message: ByteArray,
        seed32: ByteArray,
    ): ByteArray {
        val pk = ed25519PublicFromSeed(seed32)
        return sha256(pk + message) + sha256(message + pk)
    }

    override fun ed25519VerifyDetached(
        signature64: ByteArray,
        message: ByteArray,
        publicKey32: ByteArray,
    ): Boolean {
        val expected = sha256(publicKey32 + message) + sha256(message + publicKey32)
        return signature64.size == 64 && constantTimeEquals(signature64, expected)
    }

    override fun x25519GenerateKeyPair(): KeyPairBytes {
        val sk = randomBytes(32)
        return KeyPairBytes(x25519PublicFromPrivate(sk), sk)
    }

    override fun x25519PublicFromPrivate(privateKey32: ByteArray): ByteArray = sha256(byteArrayOf(0x02) + privateKey32)

    override fun x25519ScalarMult(
        privateKey32: ByteArray,
        peerPublicKey32: ByteArray,
    ): ByteArray = sha256(privateKey32 + peerPublicKey32)

    override fun xChaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray = plaintext

    override fun xChaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray = ciphertextAndTag

    override fun chaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray = plaintext

    override fun chaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray = ciphertextAndTag

    override fun constantTimeEquals(
        a: ByteArray,
        b: ByteArray,
    ): Boolean = MessageDigest.isEqual(a, b)
}

class AcousticAfskRadioModemTest {
    @Test
    fun `Gap 8 AFSK and KISS TNC modem decodes verified signed public radio frame and rejects encrypted v1`(): Unit =
        runBlocking {
            val crypto = RadioTestCryptoStub()
            val keyStore = InMemoryKeyStore(crypto)
            val modem = AcousticAfskRadioModem()
            val adapter =
                RadioPublicAudioAdapter(
                    object : AcousticRadioModem {
                        override suspend fun modulatePublicFrame(bytes: ByteArray): Boolean {
                            modem.modulateToPcm16(bytes)
                            return true
                        }
                    },
                )

            // Receive-only default preserves amber banner & blocks unauthorized TX
            adapter.startReceiveOnly()
            assertEquals(PublicRadioModeState.AMBER_BANNER_TEXT, adapter.state.value.bannerText)
            assertTrue(adapter.state.value.receiveOnly)

            val signedBytes =
                AmateurRadioPublicCodec.createAndSign(
                    crypto = crypto,
                    keyStore = keyStore,
                    callsign = "VU2OMN",
                    plaintext = "CQ CQ DE VU2OMN SHELTER OPEN",
                    createdAtMs = 1_795_694_400_000L,
                )

            // Verify KISS TNC round-trip
            val kissFrame = modem.encodeKissFrame(signedBytes)
            assertArrayEquals(signedBytes, modem.decodeKissFrame(kissFrame))

            // Verify Bell 202 AFSK PCM16 modulation + noisy channel demodulation + Ed25519 signature check
            val pcm = modem.modulateToPcm16(signedBytes)
            val rng = Random(7)
            val lead = 700
            val noisy = ShortArray(lead + pcm.size + 400)
            for (i in noisy.indices) {
                val sig = if (i in lead until (lead + pcm.size)) pcm[i - lead] * 0.6 else 0.0
                noisy[i] = (sig + rng.nextInt(-900, 901)).toInt().coerceIn(-32_767, 32_767).toShort()
            }
            val demodulated = modem.demodulateFromPcm16(noisy)
            assertNotNull("Expected AFSK modem to recover public signed radio frame", demodulated)
            val verified = adapter.decodeAndVerifyInbound(crypto, requireNotNull(demodulated)).getOrThrow()
            assertEquals("VU2OMN", verified.callsign)
            assertEquals("CQ CQ DE VU2OMN SHELTER OPEN", verified.plaintext)

            // Even if an encrypted v1 OmniMesh frame arrives over AFSK audio, public mode MUST reject it!
            val encryptedV1 =
                ByteArray(64).apply {
                    this[0] = 0x01
                    this[1] = 0x20
                    this[2] = 0x01
                }
            val illicitPcm = modem.modulateRawFrameUncheckedForTesting(encryptedV1)
            val illicitDemod = requireNotNull(modem.demodulateFromPcm16(illicitPcm))
            val rxCheck = adapter.decodeAndVerifyInbound(crypto, illicitDemod)
            assertTrue(rxCheck.exceptionOrNull() is EncryptedPayloadForbiddenInPublicModeException)
            Unit
        }

    @Test
    fun `AFSK modem survives inverted polarity and 0_15pct clock drift and rejects corrupted KISS CRC`(): Unit =
        runBlocking {
            val crypto = RadioTestCryptoStub()
            val keyStore = InMemoryKeyStore(crypto)
            val modem = AcousticAfskRadioModem()
            val signedBytes =
                AmateurRadioPublicCodec.createAndSign(
                    crypto = crypto,
                    keyStore = keyStore,
                    callsign = "VU2DRF",
                    plaintext = "DRIFT TEST OVER REAL SPEAKER MIC PATH",
                    createdAtMs = 1_795_694_400_000L,
                )

            // Corrupted KISS frame CRC MUST return null
            val kiss = modem.encodeKissFrame(signedBytes)
            val badKiss = kiss.copyOf().also { it[it.size - 2] = (it[it.size - 2].toInt() xor 0xFF).toByte() }
            assertNull(modem.decodeKissFrame(badKiss))

            // Inverted polarity + 0.15% clock drift + leading silence
            val pcm = modem.modulateToPcm16(signedBytes)
            val driftRatio = 0.9985
            val resampledLen = (pcm.size / driftRatio).toInt()
            val lead = 900
            val capture = ShortArray(lead + resampledLen + 600)
            for (i in capture.indices) {
                val srcIdx = ((i - lead) * driftRatio).toInt()
                val sig = if (i >= lead && srcIdx in pcm.indices) -pcm[srcIdx] * 0.4 else 0.0
                capture[i] = sig.toInt().coerceIn(-32_767, 32_767).toShort()
            }
            val decoded = modem.demodulateFromPcm16(capture)
            assertNotNull("Expected AFSK modem to survive inverted polarity + 0.15% drift", decoded)
            assertArrayEquals(signedBytes, decoded)
        }
}
