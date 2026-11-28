package com.omnimesh.transport.wifi

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyPairBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom

private class WifiTestSha256Backend : CryptoBackend {
    private val rng = SecureRandom()

    override fun randomBytes(size: Int): ByteArray = ByteArray(size).also { rng.nextBytes(it) }

    override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    override fun hmacSha256(
        key32: ByteArray,
        message: ByteArray,
    ): ByteArray = sha256(key32 + message)

    override fun ed25519GenerateKeyPair(): KeyPairBytes = KeyPairBytes(ByteArray(32), ByteArray(32))

    override fun ed25519PublicFromSeed(seed32: ByteArray): ByteArray = ByteArray(32)

    override fun ed25519SignDetached(
        message: ByteArray,
        seed32: ByteArray,
    ): ByteArray = ByteArray(64)

    override fun ed25519VerifyDetached(
        signature64: ByteArray,
        message: ByteArray,
        publicKey32: ByteArray,
    ): Boolean = false

    override fun x25519GenerateKeyPair(): KeyPairBytes = KeyPairBytes(ByteArray(32), ByteArray(32))

    override fun x25519PublicFromPrivate(privateKey32: ByteArray): ByteArray = ByteArray(32)

    override fun x25519ScalarMult(
        privateKey32: ByteArray,
        peerPublicKey32: ByteArray,
    ): ByteArray = ByteArray(32)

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

class WifiResumableSocketTransferTest {
    @Test
    fun `Gap 5 Wi-Fi TCP transfer resumes after mid-transfer disconnect and verifies SHA-256 integrity`(): Unit =
        runBlocking {
            val crypto = WifiTestSha256Backend()
            val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val server = WifiResumableServer(crypto)
            val port = server.start(serverScope, port = 0)
            try {
                // 96 KB file split into 6 x 16 KB chunks
                val originalFile = ByteArray(96 * 1024) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
                val client = WifiResumableClient(crypto, chunkSize = 16 * 1024)
                val (manifest, chunks) = client.prepareTransfer("shelter-map.jpg", "image/jpeg", originalFile)
                assertEquals(6, manifest.chunkCount)

                // Attempt 1: disconnect mid-transfer after sending only 2 of 6 chunks
                val firstAttempt =
                    client.sendResumable(
                        host = "127.0.0.1",
                        port = port,
                        manifest = manifest,
                        chunks = chunks,
                        disconnectAfterChunksForTest = 2,
                    )
                assertFalse(firstAttempt.completed)
                assertEquals(2, firstAttempt.chunksSentThisAttempt)
                assertNull(server.completedBytesFor(manifest.transferId))
                assertEquals(listOf(2, 3, 4, 5), server.missingChunksFor(manifest.transferId))

                // Attempt 2: reconnect & resume -> sends ONLY remaining 4 chunks and passes full SHA-256 check!
                val resumedAttempt =
                    client.sendResumable(
                        host = "127.0.0.1",
                        port = port,
                        manifest = manifest,
                        chunks = chunks,
                    )
                assertTrue(resumedAttempt.completed)
                assertEquals(4, resumedAttempt.chunksSentThisAttempt)
                assertEquals(WifiUpgradeStage.COMPLETED, server.coordinator.state.value.stage)
                assertArrayEquals(originalFile, server.completedBytesFor(manifest.transferId))
            } finally {
                server.stop()
                serverScope.cancel()
            }
            Unit
        }
}
