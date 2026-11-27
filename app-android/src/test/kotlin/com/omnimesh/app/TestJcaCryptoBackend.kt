package com.omnimesh.app

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyPairBytes
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.store.Bytes
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JDK 21 JCA cryptographic backend implementing genuine RFC 8032 Ed25519, RFC 7748 X25519,
 * RFC 8439 ChaCha20-Poly1305, and draft-irtf-cfrg-xchacha XChaCha20-Poly1305 for Robolectric
 * integration tests (avoiding Android-only `.so` libsodium native libraries on desktop JVM).
 */
internal class TestJcaCryptoBackend : CryptoBackend {
    private val rng = SecureRandom()

    override fun randomBytes(size: Int): ByteArray = ByteArray(size).also { rng.nextBytes(it) }

    override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    override fun hmacSha256(
        key32: ByteArray,
        message: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key32, "HmacSHA256"))
        return mac.doFinal(message)
    }

    override fun ed25519GenerateKeyPair(): KeyPairBytes {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val seed =
            kp.private.encoded
                .takeLast(32)
                .toByteArray()
        val pub =
            kp.public.encoded
                .takeLast(32)
                .toByteArray()
        ed25519PubBySeed[Bytes.copyOf(seed).toHexLower()] = pub.copyOf()
        return KeyPairBytes(publicKey = pub, privateKey = seed)
    }

    override fun ed25519PublicFromSeed(seed32: ByteArray): ByteArray =
        ed25519PubBySeed[Bytes.copyOf(seed32).toHexLower()]?.copyOf()
            ?: error("Unknown Ed25519 test seed")

    override fun ed25519SignDetached(
        message: ByteArray,
        seed32: ByteArray,
    ): ByteArray {
        val kf = KeyFactory.getInstance("Ed25519")
        val privKey = kf.generatePrivate(PKCS8EncodedKeySpec(ED25519_PKCS8_PREFIX + seed32))
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(privKey)
        sig.update(message)
        return sig.sign()
    }

    override fun ed25519VerifyDetached(
        signature64: ByteArray,
        message: ByteArray,
        publicKey32: ByteArray,
    ): Boolean =
        runCatching {
            val kf = KeyFactory.getInstance("Ed25519")
            val pubKey = kf.generatePublic(X509EncodedKeySpec(ED25519_X509_PREFIX + publicKey32))
            val sig = Signature.getInstance("Ed25519")
            sig.initVerify(pubKey)
            sig.update(message)
            sig.verify(signature64)
        }.getOrDefault(false)

    override fun x25519GenerateKeyPair(): KeyPairBytes {
        val kp = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val sk =
            kp.private.encoded
                .takeLast(32)
                .toByteArray()
        val pk =
            kp.public.encoded
                .takeLast(32)
                .toByteArray()
        return KeyPairBytes(publicKey = pk, privateKey = sk)
    }

    override fun x25519PublicFromPrivate(privateKey32: ByteArray): ByteArray =
        requireNotNull(x25519ScalarMult(privateKey32, X25519_BASEPOINT))

    override fun x25519ScalarMult(
        privateKey32: ByteArray,
        peerPublicKey32: ByteArray,
    ): ByteArray? =
        runCatching {
            val kf = KeyFactory.getInstance("X25519")
            val priv = kf.generatePrivate(PKCS8EncodedKeySpec(X25519_PKCS8_PREFIX + privateKey32))
            val pub = kf.generatePublic(X509EncodedKeySpec(X25519_X509_PREFIX + peerPublicKey32))
            val ka = KeyAgreement.getInstance("X25519")
            ka.init(priv)
            ka.doPhase(pub, true)
            val shared = ka.generateSecret()
            if (ProtocolCrypto.isAllZero(shared)) null else shared
        }.getOrNull()

    override fun xChaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val subkey = hChaCha20(key32, nonce24.copyOfRange(0, 16))
        val nonce12 = ByteArray(4) + nonce24.copyOfRange(16, 24)
        return chaCha20Poly1305Encrypt(subkey, nonce12, plaintext, aad)
    }

    override fun xChaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray? {
        val subkey = hChaCha20(key32, nonce24.copyOfRange(0, 16))
        val nonce12 = ByteArray(4) + nonce24.copyOfRange(16, 24)
        return chaCha20Poly1305Decrypt(subkey, nonce12, ciphertextAndTag, aad)
    }

    override fun chaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "ChaCha20"), IvParameterSpec(nonce12))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    override fun chaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray? =
        try {
            val cipher = Cipher.getInstance("ChaCha20-Poly1305")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "ChaCha20"), IvParameterSpec(nonce12))
            if (aad.isNotEmpty()) cipher.updateAAD(aad)
            cipher.doFinal(ciphertextAndTag)
        } catch (_: AEADBadTagException) {
            null
        }

    override fun constantTimeEquals(
        a: ByteArray,
        b: ByteArray,
    ): Boolean = MessageDigest.isEqual(a, b)

    private fun hChaCha20(
        key32: ByteArray,
        nonce16: ByteArray,
    ): ByteArray {
        val state = IntArray(16)
        state[0] = 0x61707865
        state[1] = 0x3320646e
        state[2] = 0x79622d32
        state[3] = 0x6b206574
        val keyBuf = ByteBuffer.wrap(key32).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 8) state[4 + i] = keyBuf.int
        val nonceBuf = ByteBuffer.wrap(nonce16).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 4) state[12 + i] = nonceBuf.int
        repeat(10) {
            quarterRound(state, 0, 4, 8, 12)
            quarterRound(state, 1, 5, 9, 13)
            quarterRound(state, 2, 6, 10, 14)
            quarterRound(state, 3, 7, 11, 15)
            quarterRound(state, 0, 5, 10, 15)
            quarterRound(state, 1, 6, 11, 12)
            quarterRound(state, 2, 7, 8, 13)
            quarterRound(state, 3, 4, 9, 14)
        }
        val out = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        for (idx in intArrayOf(0, 1, 2, 3, 12, 13, 14, 15)) out.putInt(state[idx])
        return out.array()
    }

    private fun quarterRound(
        s: IntArray,
        a: Int,
        b: Int,
        c: Int,
        d: Int,
    ) {
        s[a] += s[b]
        s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
        s[c] += s[d]
        s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
        s[a] += s[b]
        s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
        s[c] += s[d]
        s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
    }

    private companion object {
        private val ed25519PubBySeed = ConcurrentHashMap<String, ByteArray>()
        private val ED25519_PKCS8_PREFIX = Bytes.fromHex("302e020100300506032b657004220420").toByteArray()
        private val ED25519_X509_PREFIX = Bytes.fromHex("302a300506032b6570032100").toByteArray()
        private val X25519_PKCS8_PREFIX = Bytes.fromHex("302e020100300506032b656e04220420").toByteArray()
        private val X25519_X509_PREFIX = Bytes.fromHex("302a300506032b656e032100").toByteArray()
        private val X25519_BASEPOINT = ByteArray(32).apply { this[0] = 9 }
    }
}
