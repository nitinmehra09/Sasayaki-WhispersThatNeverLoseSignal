package com.omnimesh.core

import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyPairBytes
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.ProtocolCrypto
import java.security.MessageDigest

internal class TestClock(
    var wallMs: Long = 1_795_694_400_000L,
    var monotonicMs: Long = 10_000L,
) : OmniClock {
    override fun nowWallMs(): Long = wallMs

    override fun nowMonotonicMs(): Long = monotonicMs

    fun advanceMs(deltaMs: Long) {
        wallMs += deltaMs
        monotonicMs += deltaMs
    }
}

internal class TestLazySodiumBackend(
    private val sodium: LazySodiumJava = LazySodiumJava(SodiumJava()),
) : CryptoBackend {
    override fun randomBytes(size: Int): ByteArray = sodium.randomBytesBuf(size)

    override fun sha256(data: ByteArray): ByteArray {
        val out = ByteArray(32)
        check(sodium.cryptoHashSha256(out, data, data.size.toLong()))
        return out
    }

    override fun hmacSha256(
        key32: ByteArray,
        message: ByteArray,
    ): ByteArray {
        val out = ByteArray(32)
        check(sodium.cryptoAuthHMACSha256(out, message, message.size.toLong(), key32))
        return out
    }

    override fun ed25519GenerateKeyPair(): KeyPairBytes {
        val seed = randomBytes(32)
        return KeyPairBytes(ed25519PublicFromSeed(seed), seed)
    }

    override fun ed25519PublicFromSeed(seed32: ByteArray): ByteArray {
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        check(sodium.cryptoSignSeedKeypair(pk, sk, seed32))
        sk.fill(0)
        return pk
    }

    override fun ed25519SignDetached(
        message: ByteArray,
        seed32: ByteArray,
    ): ByteArray {
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        val sig = ByteArray(64)
        check(sodium.cryptoSignSeedKeypair(pk, sk, seed32))
        check(sodium.cryptoSignDetached(sig, message, message.size.toLong(), sk))
        sk.fill(0)
        return sig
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
        return KeyPairBytes(x25519PublicFromPrivate(sk), sk)
    }

    override fun x25519PublicFromPrivate(privateKey32: ByteArray): ByteArray {
        val pk = ByteArray(32)
        check(sodium.cryptoScalarMultBase(pk, privateKey32))
        return pk
    }

    override fun x25519ScalarMult(
        privateKey32: ByteArray,
        peerPublicKey32: ByteArray,
    ): ByteArray? {
        val shared = ByteArray(32)
        val ok = sodium.cryptoScalarMult(shared, privateKey32, peerPublicKey32)
        if (!ok || ProtocolCrypto.isAllZero(shared)) {
            shared.fill(0)
            return null
        }
        return shared
    }

    override fun xChaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val out = ByteArray(plaintext.size + 16)
        check(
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
            ),
        )
        return out
    }

    override fun xChaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray? {
        if (ciphertextAndTag.size < 16) return null
        val out = ByteArray(ciphertextAndTag.size - 16)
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
        val out = ByteArray(plaintext.size + 16)
        check(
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
            ),
        )
        return out
    }

    override fun chaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray? {
        if (ciphertextAndTag.size < 16) return null
        val out = ByteArray(ciphertextAndTag.size - 16)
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
}
