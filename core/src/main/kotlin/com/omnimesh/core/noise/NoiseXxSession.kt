package com.omnimesh.core.noise

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.store.Bytes
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Phase 3 `Noise_XX_25519_ChaChaPoly_SHA256` live direct-link session (`docs/OmniMesh-Project-Doc.md` §7.2 & §10 Phase 3).
 *
 * Uses vetted libsodium X25519 + SHA-256 + HMAC-SHA256 (HKDF) + IETF ChaCha20-Poly1305.
 * Retains the store-and-forward delayed envelope path for offline peers.
 */
public class NoiseCipherState(
    private val crypto: CryptoBackend,
    private val key32: ByteArray,
) {
    private var nonceCounter: Long = 0L

    public fun encryptWithAd(
        ad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray {
        val nonce = buildNonce(nonceCounter++)
        return crypto.chaCha20Poly1305Encrypt(key32, nonce, plaintext, ad)
    }

    public fun decryptWithAd(
        ad: ByteArray,
        ciphertextAndTag: ByteArray,
    ): ByteArray? {
        val nonce = buildNonce(nonceCounter)
        val pt = crypto.chaCha20Poly1305Decrypt(key32, nonce, ciphertextAndTag, ad) ?: return null
        nonceCounter++
        return pt
    }

    public fun destroy() {
        crypto.zeroize(key32)
    }

    private fun buildNonce(n: Long): ByteArray =
        ByteBuffer
            .allocate(12)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putLong(n)
            .array()
}

public data class NoiseTransportSession(
    val sendCipher: NoiseCipherState,
    val recvCipher: NoiseCipherState,
    val remoteStaticPublicKey: Bytes,
    val handshakeHash: Bytes,
) {
    public fun destroy() {
        sendCipher.destroy()
        recvCipher.destroy()
    }
}

public class NoiseXxHandshake(
    private val crypto: CryptoBackend,
    private val initiator: Boolean,
    private val localStaticPrivate32: ByteArray,
    private val localStaticPublic32: ByteArray,
) {
    private var ck: ByteArray
    private var h: ByteArray
    private var k: ByteArray? = null
    private var n: Long = 0L

    private var localEphPriv: ByteArray? = null
    private var localEphPub: ByteArray? = null
    private var remoteEphPub: ByteArray? = null
    private var remoteStaticPub: ByteArray? = null
    private var step: Int = 0

    init {
        val nameBytes = PROTOCOL_NAME.toByteArray(Charsets.US_ASCII)
        h = if (nameBytes.size <= 32) nameBytes.copyOf(32) else crypto.sha256(nameBytes)
        ck = h.copyOf()
        mixHash(ByteArray(0)) // empty prologue
    }

    /** Initiator step 1 (`-> e`) or Responder step 2 (`<- e, ee, s, es`) or Initiator step 3 (`-> s, se`). */
    public fun writeMessage(payload: ByteArray = ByteArray(0)): ByteArray {
        val out = mutableListOf<Byte>()
        when {
            initiator && step == 0 -> {
                val eph = crypto.x25519GenerateKeyPair()
                localEphPriv = eph.privateKey
                localEphPub = eph.publicKey
                out.addAll(eph.publicKey.toList())
                mixHash(eph.publicKey)
                out.addAll(encryptAndHash(payload).toList())
                step = 1
            }

            !initiator && step == 1 -> {
                val eph = crypto.x25519GenerateKeyPair()
                localEphPriv = eph.privateKey
                localEphPub = eph.publicKey
                out.addAll(eph.publicKey.toList())
                mixHash(eph.publicKey)
                dhAndMixKey(eph.privateKey, requireNotNull(remoteEphPub))
                out.addAll(encryptAndHash(localStaticPublic32).toList())
                dhAndMixKey(localStaticPrivate32, requireNotNull(remoteEphPub))
                out.addAll(encryptAndHash(payload).toList())
                step = 2
            }

            initiator && step == 2 -> {
                out.addAll(encryptAndHash(localStaticPublic32).toList())
                dhAndMixKey(localStaticPrivate32, requireNotNull(remoteEphPub))
                out.addAll(encryptAndHash(payload).toList())
                step = 3
            }

            else -> error("Invalid Noise XX write step=$step initiator=$initiator")
        }
        return out.toByteArray()
    }

    public fun readMessage(message: ByteArray): ByteArray {
        var pos = 0
        return when {
            !initiator && step == 0 -> {
                require(message.size >= 32) { "Truncated Noise XX msg 1" }
                val re = message.copyOfRange(0, 32)
                pos = 32
                remoteEphPub = re
                mixHash(re)
                val pt = decryptAndHash(message.copyOfRange(pos, message.size))
                step = 1
                pt
            }

            initiator && step == 1 -> {
                require(message.size >= 32 + 48) { "Truncated Noise XX msg 2" }
                val re = message.copyOfRange(0, 32)
                pos = 32
                remoteEphPub = re
                mixHash(re)
                dhAndMixKey(requireNotNull(localEphPriv), re)
                val encRs = message.copyOfRange(pos, pos + 48)
                pos += 48
                val rs = decryptAndHash(encRs)
                remoteStaticPub = rs
                dhAndMixKey(requireNotNull(localEphPriv), rs)
                val pt = decryptAndHash(message.copyOfRange(pos, message.size))
                step = 2
                pt
            }

            !initiator && step == 2 -> {
                require(message.size >= 48) { "Truncated Noise XX msg 3" }
                val encRs = message.copyOfRange(0, 48)
                pos = 48
                val rs = decryptAndHash(encRs)
                remoteStaticPub = rs
                dhAndMixKey(requireNotNull(localEphPriv), rs)
                val pt = decryptAndHash(message.copyOfRange(pos, message.size))
                step = 3
                pt
            }

            else -> error("Invalid Noise XX read step=$step initiator=$initiator")
        }
    }

    public fun split(): NoiseTransportSession {
        require(step == 3) { "Noise XX handshake not complete" }
        val (k1, k2) = hkdf2(ck, ByteArray(0))
        localEphPriv?.let { crypto.zeroize(it) }
        k?.let { crypto.zeroize(it) }
        crypto.zeroize(ck)
        val sendKey = if (initiator) k1 else k2
        val recvKey = if (initiator) k2 else k1
        return NoiseTransportSession(
            sendCipher = NoiseCipherState(crypto, sendKey),
            recvCipher = NoiseCipherState(crypto, recvKey),
            remoteStaticPublicKey = Bytes.copyOf(requireNotNull(remoteStaticPub)),
            handshakeHash = Bytes.copyOf(h),
        )
    }

    private fun mixHash(data: ByteArray) {
        h = crypto.sha256(h + data)
    }

    private fun dhAndMixKey(
        priv32: ByteArray,
        pub32: ByteArray,
    ) {
        val dh = crypto.x25519ScalarMult(priv32, pub32) ?: error("Low-order X25519 key in Noise handshake")
        val (newCk, newK) = hkdf2(ck, dh)
        crypto.zeroize(dh)
        crypto.zeroize(ck)
        k?.let { crypto.zeroize(it) }
        ck = newCk
        k = newK
        n = 0L
    }

    private fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val activeKey = k ?: return plaintext.also { mixHash(it) }
        val nonce =
            ByteBuffer
                .allocate(12)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0)
                .putLong(n++)
                .array()
        val ct = crypto.chaCha20Poly1305Encrypt(activeKey, nonce, plaintext, h)
        mixHash(ct)
        return ct
    }

    private fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val activeKey = k ?: return ciphertext.also { mixHash(ciphertext) }
        val nonce =
            ByteBuffer
                .allocate(12)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0)
                .putLong(n++)
                .array()
        val pt =
            crypto.chaCha20Poly1305Decrypt(activeKey, nonce, ciphertext, h)
                ?: throw SecurityException("Noise XX AEAD authentication failed")
        mixHash(ciphertext)
        return pt
    }

    private fun hkdf2(
        chainingKey32: ByteArray,
        ikm: ByteArray,
    ): Pair<ByteArray, ByteArray> {
        val tempKey = crypto.hmacSha256(chainingKey32, ikm)
        val out1 = crypto.hmacSha256(tempKey, byteArrayOf(0x01))
        val out2 = crypto.hmacSha256(tempKey, out1 + byteArrayOf(0x02))
        crypto.zeroize(tempKey)
        return out1 to out2
    }

    private companion object {
        const val PROTOCOL_NAME = "Noise_XX_25519_ChaChaPoly_SHA256"
    }
}
