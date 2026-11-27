package com.omnimesh.core.crypto

import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.store.Bytes
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Injectable wall and monotonic clock for deterministic expiry, backoff, and auto-off testing.
 */
public interface OmniClock {
    public fun nowWallMs(): Long

    public fun nowMonotonicMs(): Long
}

public object SystemOmniClock : OmniClock {
    override fun nowWallMs(): Long = System.currentTimeMillis()

    override fun nowMonotonicMs(): Long = System.nanoTime() / NANOS_PER_MILLI

    private const val NANOS_PER_MILLI = 1_000_000L
}

/**
 * Raw cryptographic key pair. Callers are responsible for zeroizing [privateKey] when no longer needed.
 */
public class KeyPairBytes(
    public val publicKey: ByteArray,
    public val privateKey: ByteArray,
)

/**
 * Platform-independent cryptographic primitive boundary implemented by libsodium wrappers
 * (`lazysodium-java` on JVM/simulator and `lazysodium-android` on Android).
 *
 * Keeps `:core` free of JNA/Android/platform bindings.
 */
public interface CryptoBackend {
    public fun randomBytes(size: Int): ByteArray

    public fun sha256(data: ByteArray): ByteArray

    public fun hmacSha256(
        key32: ByteArray,
        message: ByteArray,
    ): ByteArray

    /** Generates a 32-byte Ed25519 seed (privateKey) and 32-byte public key. */
    public fun ed25519GenerateKeyPair(): KeyPairBytes

    public fun ed25519PublicFromSeed(seed32: ByteArray): ByteArray

    public fun ed25519SignDetached(
        message: ByteArray,
        seed32: ByteArray,
    ): ByteArray

    public fun ed25519VerifyDetached(
        signature64: ByteArray,
        message: ByteArray,
        publicKey32: ByteArray,
    ): Boolean

    /** Generates a 32-byte X25519 private key and 32-byte public key. */
    public fun x25519GenerateKeyPair(): KeyPairBytes

    public fun x25519PublicFromPrivate(privateKey32: ByteArray): ByteArray

    /**
     * Computes X25519 Diffie-Hellman shared secret.
     * Returns `null` on libsodium error or all-zero / low-order point output.
     */
    public fun x25519ScalarMult(
        privateKey32: ByteArray,
        peerPublicKey32: ByteArray,
    ): ByteArray?

    public fun xChaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray

    public fun xChaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce24: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray?

    public fun chaCha20Poly1305Encrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray

    public fun chaCha20Poly1305Decrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray?

    public fun constantTimeEquals(
        a: ByteArray,
        b: ByteArray,
    ): Boolean

    public fun zeroize(data: ByteArray) {
        data.fill(0)
    }
}

public data class DerivedAeadMaterial(
    val prk: ByteArray,
    val aeadKey: ByteArray,
    val aeadNonce: ByteArray,
) {
    public fun zeroize(crypto: CryptoBackend) {
        crypto.zeroize(prk)
        crypto.zeroize(aeadKey)
        crypto.zeroize(aeadNonce)
    }
}

/**
 * Deterministic protocol cryptographic derivations matching `docs/protocol-spec.md` Section 4 & 5.
 */
public object ProtocolCrypto {
    private val DOMAIN_KEYID = "omnimesh.v1.keyid".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_FINGERPRINT = "omnimesh.v1.fingerprint".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_PAYLOAD = "omnimesh.v1.payload".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_SIGN = "omnimesh.v1.sign".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_HKDF_SALT = "omnimesh.v1.envelope.hkdf.salt".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_AEAD_KEY = "omnimesh.v1.envelope.aead.key".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_AEAD_NONCE = "omnimesh.v1.envelope.aead.nonce".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_RCPT_TAG = "omnimesh.v1.rcpt".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_AEAD_AAD = "omnimesh.v1.aead".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_NOSTR_MAILBOX = "omnimesh.v1.nostr.mailbox".toByteArray(Charsets.US_ASCII)

    public fun hkdfSalt(crypto: CryptoBackend): ByteArray = crypto.sha256(DOMAIN_HKDF_SALT)

    public fun deriveKeyId(
        crypto: CryptoBackend,
        ed25519Pk: ByteArray,
        x25519Pk: ByteArray,
    ): Bytes {
        require(ed25519Pk.size == 32 && x25519Pk.size == 32) { "Public keys must be 32 bytes" }
        val input = ByteArray(DOMAIN_KEYID.size + 64)
        System.arraycopy(DOMAIN_KEYID, 0, input, 0, DOMAIN_KEYID.size)
        System.arraycopy(ed25519Pk, 0, input, DOMAIN_KEYID.size, 32)
        System.arraycopy(x25519Pk, 0, input, DOMAIN_KEYID.size + 32, 32)
        return Bytes.copyOf(crypto.sha256(input).copyOfRange(0, 8))
    }

    public fun deriveFingerprint(
        crypto: CryptoBackend,
        ed25519Pk: ByteArray,
        x25519Pk: ByteArray,
    ): String {
        require(ed25519Pk.size == 32 && x25519Pk.size == 32) { "Public keys must be 32 bytes" }
        val input = ByteArray(DOMAIN_FINGERPRINT.size + 64)
        System.arraycopy(DOMAIN_FINGERPRINT, 0, input, 0, DOMAIN_FINGERPRINT.size)
        System.arraycopy(ed25519Pk, 0, input, DOMAIN_FINGERPRINT.size, 32)
        System.arraycopy(x25519Pk, 0, input, DOMAIN_FINGERPRINT.size + 32, 32)
        val hex = Bytes.copyOf(crypto.sha256(input).copyOfRange(0, 15)).toHexLower().uppercase()
        return (0 until 30 step 5).joinToString("-") { hex.substring(it, it + 5) }
    }

    public fun normalizeFingerprint(fingerprint: String): String =
        fingerprint.filter { !it.isWhitespace() && it != '-' }.uppercase()

    public fun deriveNostrMailboxTag(
        crypto: CryptoBackend,
        recipientX25519Pk: ByteArray,
        dayBucket: Long,
    ): String {
        require(recipientX25519Pk.size == 32) { "recipientX25519Pk must be 32 bytes" }
        val msg =
            ByteBuffer
                .allocate(DOMAIN_NOSTR_MAILBOX.size + 8)
                .order(ByteOrder.BIG_ENDIAN)
                .put(DOMAIN_NOSTR_MAILBOX)
                .putLong(dayBucket)
                .array()
        val digest = crypto.hmacSha256(recipientX25519Pk, msg)
        return "om1-m-" + Bytes.copyOf(digest.copyOfRange(0, 16)).toHexLower()
    }

    public fun quantizeRelayExpirySec(expiresAtMs: Long): Long =
        ((expiresAtMs + ProtocolConstants.RELAY_EXPIRY_QUANTUM_MS - 1L) / ProtocolConstants.RELAY_EXPIRY_QUANTUM_MS) *
            ProtocolConstants.RELAY_EXPIRY_QUANTUM_SEC

    public fun computePayloadHash(
        crypto: CryptoBackend,
        msgType: Int,
        bodyCanonicalBytes: ByteArray,
    ): ByteArray {
        val input = ByteArray(DOMAIN_PAYLOAD.size + 1 + bodyCanonicalBytes.size)
        System.arraycopy(DOMAIN_PAYLOAD, 0, input, 0, DOMAIN_PAYLOAD.size)
        input[DOMAIN_PAYLOAD.size] = msgType.toByte()
        System.arraycopy(bodyCanonicalBytes, 0, input, DOMAIN_PAYLOAD.size + 1, bodyCanonicalBytes.size)
        return crypto.sha256(input)
    }

    public fun buildCanonicalSignedBytes(
        protocolVersion: Int,
        msgType: Int,
        msgId: ByteArray,
        senderIdentity: PublicIdentity,
        recipientEd25519Pk: ByteArray,
        recipientKeyId: ByteArray,
        createdAtMs: Long,
        expiresAtMs: Long,
        payloadHash: ByteArray,
    ): ByteArray {
        require(msgId.size == 16 && payloadHash.size == 32)
        val buf = ByteBuffer.allocate(ProtocolConstants.CANONICAL_SIGNED_LEN).order(ByteOrder.BIG_ENDIAN)
        buf.put(DOMAIN_SIGN)
        buf.put(protocolVersion.toByte())
        buf.put(msgType.toByte())
        buf.put(msgId)
        buf.put(senderIdentity.ed25519PublicKey.toByteArray())
        buf.put(senderIdentity.x25519PublicKey.toByteArray())
        buf.put(senderIdentity.keyId.toByteArray())
        buf.put(recipientEd25519Pk)
        buf.put(recipientKeyId)
        buf.putLong(createdAtMs)
        buf.putLong(expiresAtMs)
        buf.put(payloadHash)
        return buf.array()
    }

    public fun computeRecipientTag(
        crypto: CryptoBackend,
        recipientX25519Pk: ByteArray,
        msgId: ByteArray,
        ephPk: ByteArray,
    ): ByteArray {
        val msg = ByteArray(DOMAIN_RCPT_TAG.size + 16 + 32)
        System.arraycopy(DOMAIN_RCPT_TAG, 0, msg, 0, DOMAIN_RCPT_TAG.size)
        System.arraycopy(msgId, 0, msg, DOMAIN_RCPT_TAG.size, 16)
        System.arraycopy(ephPk, 0, msg, DOMAIN_RCPT_TAG.size + 16, 32)
        return crypto.hmacSha256(recipientX25519Pk, msg).copyOfRange(0, 8)
    }

    public fun deriveAeadMaterial(
        crypto: CryptoBackend,
        sharedSecret: ByteArray,
        ephPk: ByteArray,
        recipientX25519Pk: ByteArray,
        msgId: ByteArray,
    ): DerivedAeadMaterial {
        val prk = crypto.hmacSha256(hkdfSalt(crypto), sharedSecret)
        val ctx = ByteArray(80)
        System.arraycopy(ephPk, 0, ctx, 0, 32)
        System.arraycopy(recipientX25519Pk, 0, ctx, 32, 32)
        System.arraycopy(msgId, 0, ctx, 64, 16)

        val keyInfo = ByteArray(DOMAIN_AEAD_KEY.size + 80 + 1)
        System.arraycopy(DOMAIN_AEAD_KEY, 0, keyInfo, 0, DOMAIN_AEAD_KEY.size)
        System.arraycopy(ctx, 0, keyInfo, DOMAIN_AEAD_KEY.size, 80)
        keyInfo[keyInfo.size - 1] = 0x01

        val nonceInfo = ByteArray(DOMAIN_AEAD_NONCE.size + 80 + 1)
        System.arraycopy(DOMAIN_AEAD_NONCE, 0, nonceInfo, 0, DOMAIN_AEAD_NONCE.size)
        System.arraycopy(ctx, 0, nonceInfo, DOMAIN_AEAD_NONCE.size, 80)
        nonceInfo[nonceInfo.size - 1] = 0x01

        val aeadKey = crypto.hmacSha256(prk, keyInfo)
        val aeadNonce = crypto.hmacSha256(prk, nonceInfo).copyOfRange(0, 24)
        return DerivedAeadMaterial(prk = prk, aeadKey = aeadKey, aeadNonce = aeadNonce)
    }

    public fun buildAeadAad(
        version: Int,
        msgType: Int,
        immutableFlags: Int,
        msgId: ByteArray,
        relayExpirySec: Long,
        totalEncryptedLen: Int,
        recipientTag: ByteArray,
        ephPk: ByteArray,
    ): ByteArray {
        val buf = ByteBuffer.allocate(ProtocolConstants.AEAD_AAD_LEN).order(ByteOrder.BIG_ENDIAN)
        buf.put(DOMAIN_AEAD_AAD)
        buf.put(version.toByte())
        buf.put(msgType.toByte())
        buf.put((immutableFlags and ProtocolConstants.IMMUTABLE_FLAGS_MASK).toByte())
        buf.put(msgId)
        buf.putInt(relayExpirySec.toInt())
        buf.putShort(totalEncryptedLen.toShort())
        buf.put(recipientTag)
        buf.put(ephPk)
        return buf.array()
    }

    public fun isAllZero(bytes: ByteArray): Boolean {
        var acc = 0
        for (b in bytes) {
            acc = acc or (b.toInt() and 0xFF)
        }
        return acc == 0
    }
}
