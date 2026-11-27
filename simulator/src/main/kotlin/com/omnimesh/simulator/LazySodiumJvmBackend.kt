package com.omnimesh.simulator

import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyPairBytes
import com.omnimesh.core.crypto.ProtocolCrypto
import java.security.MessageDigest

/**
 * Vetted libsodium 1.0.20 [CryptoBackend] for JVM/simulator execution via `lazysodium-java`.
 */
public class LazySodiumJvmBackend(
    private val sodium: LazySodiumJava = LazySodiumJava(SodiumJava()),
) : CryptoBackend {
    override fun randomBytes(size: Int): ByteArray = sodium.randomBytesBuf(size)

    override fun sha256(data: ByteArray): ByteArray {
        val out = ByteArray(32)
        check(sodium.cryptoHashSha256(out, data, data.size.toLong())) { "crypto_hash_sha256 failed" }
        return out
    }

    override fun hmacSha256(
        key32: ByteArray,
        message: ByteArray,
    ): ByteArray {
        require(key32.size == 32) { "HMAC-SHA256 key must be 32 bytes" }
        val out = ByteArray(32)
        check(sodium.cryptoAuthHMACSha256(out, message, message.size.toLong(), key32)) {
            "crypto_auth_hmacsha256 failed"
        }
        return out
    }

    override fun ed25519GenerateKeyPair(): KeyPairBytes {
        val seed = randomBytes(32)
        val pk = ed25519PublicFromSeed(seed)
        return KeyPairBytes(publicKey = pk, privateKey = seed)
    }

    override fun ed25519PublicFromSeed(seed32: ByteArray): ByteArray {
        require(seed32.size == 32) { "Ed25519 seed must be 32 bytes" }
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        try {
            check(sodium.cryptoSignSeedKeypair(pk, sk, seed32)) { "crypto_sign_seed_keypair failed" }
            return pk
        } finally {
            sk.fill(0)
        }
    }

    override fun ed25519SignDetached(
        message: ByteArray,
        seed32: ByteArray,
    ): ByteArray {
        require(seed32.size == 32) { "Ed25519 seed must be 32 bytes" }
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        val sig = ByteArray(64)
        try {
            check(sodium.cryptoSignSeedKeypair(pk, sk, seed32)) { "crypto_sign_seed_keypair failed" }
            check(sodium.cryptoSignDetached(sig, message, message.size.toLong(), sk)) {
                "crypto_sign_detached failed"
            }
            return sig
        } finally {
            sk.fill(0)
        }
    }

    override fun ed25519VerifyDetached(
        signature64: ByteArray,
        message: ByteArray,
        publicKey32: ByteArray,
    ): Boolean =
        signature64.size == 64 &&
            publicKey32.size == 32 &&
            sodium.cryptoSignVerifyDetached(signature64, message, message.size, publicKey32)

    override fun x25519GenerateKeyPair(): KeyPairBytes {
        val sk = randomBytes(32)
        val pk = x25519PublicFromPrivate(sk)
        return KeyPairBytes(publicKey = pk, privateKey = sk)
    }

    override fun x25519PublicFromPrivate(privateKey32: ByteArray): ByteArray {
        require(privateKey32.size == 32) { "X25519 private key must be 32 bytes" }
        val pk = ByteArray(32)
        check(sodium.cryptoScalarMultBase(pk, privateKey32)) { "crypto_scalarmult_base failed" }
        return pk
    }

    override fun x25519ScalarMult(
        privateKey32: ByteArray,
        peerPublicKey32: ByteArray,
    ): ByteArray? {
        if (privateKey32.size != 32 || peerPublicKey32.size != 32) return null
        val shared = ByteArray(32)
        val ok = sodium.cryptoScalarMult(shared, privateKey32, peerPublicKey32)
        return if (!ok || ProtocolCrypto.isAllZero(shared)) {
            shared.fill(0)
            null
        } else {
            shared
        }
    }

    override fun xChaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(key32.size == 32 && nonce24.size == 24)
        val out = ByteArray(plaintext.size + AEAD_TAG_BYTES)
        val ok =
            sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
                out,
                null,
                plaintext,
                plaintext.size.toLong(),
                aad,
                aad.size.toLong(),
                null,
                nonce24,
                key32,
            )
        check(ok) { "crypto_aead_xchacha20poly1305_ietf_encrypt failed" }
        return out
    }

    override fun xChaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray? {
        if (key32.size != 32 || nonce24.size != 24 || ciphertextAndTag.size < AEAD_TAG_BYTES) return null
        val out = ByteArray(ciphertextAndTag.size - AEAD_TAG_BYTES)
        val ok =
            sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(
                out,
                null,
                null,
                ciphertextAndTag,
                ciphertextAndTag.size.toLong(),
                aad,
                aad.size.toLong(),
                nonce24,
                key32,
            )
        return if (ok) out else null
    }

    override fun chaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(key32.size == 32 && nonce12.size == 12)
        val out = ByteArray(plaintext.size + AEAD_TAG_BYTES)
        val ok =
            sodium.cryptoAeadChaCha20Poly1305IetfEncrypt(
                out,
                null,
                plaintext,
                plaintext.size.toLong(),
                aad,
                aad.size.toLong(),
                null,
                nonce12,
                key32,
            )
        check(ok) { "crypto_aead_chacha20poly1305_ietf_encrypt failed" }
        return out
    }

    override fun chaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray? {
        if (key32.size != 32 || nonce12.size != 12 || ciphertextAndTag.size < AEAD_TAG_BYTES) return null
        val out = ByteArray(ciphertextAndTag.size - AEAD_TAG_BYTES)
        val ok =
            sodium.cryptoAeadChaCha20Poly1305IetfDecrypt(
                out,
                null,
                null,
                ciphertextAndTag,
                ciphertextAndTag.size.toLong(),
                aad,
                aad.size.toLong(),
                nonce12,
                key32,
            )
        return if (ok) out else null
    }

    override fun constantTimeEquals(
        a: ByteArray,
        b: ByteArray,
    ): Boolean = MessageDigest.isEqual(a, b)

    private companion object {
        const val AEAD_TAG_BYTES = 16
    }
}
