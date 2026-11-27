package com.omnimesh.core.crypto

import com.omnimesh.core.store.Bytes

/**
 * Local device public identity metadata managed by [KeyStore].
 *
 * Draft contract (Phase 0 `A0.2`, aligned during `AB0.1`) — pending joint `AB0.2` freeze.
 * Key-wrapping and key-first wipe rules are specified in `docs/storage-and-keystore-contract.md`.
 */
public data class PublicIdentity(
    val ed25519PublicKey: Bytes,
    val x25519PublicKey: Bytes,
    val keyId: Bytes,
) {
    init {
        require(ed25519PublicKey.size == PUBLIC_KEY_BYTES) { "Ed25519 public key must be 32 bytes" }
        require(x25519PublicKey.size == PUBLIC_KEY_BYTES) { "X25519 public key must be 32 bytes" }
        require(keyId.size == KEY_ID_BYTES) { "keyId must be 8 bytes" }
    }

    public companion object {
        public const val PUBLIC_KEY_BYTES: Int = 32
        public const val KEY_ID_BYTES: Int = 8
    }
}

/**
 * Local X25519 decryption key descriptor used during receiver key selection.
 */
public data class DecryptionKeyDescriptor(
    val keyId: Bytes,
    val x25519PublicKey: Bytes,
    val isPrimary: Boolean,
) {
    init {
        require(keyId.size == PublicIdentity.KEY_ID_BYTES) { "keyId must be 8 bytes" }
        require(x25519PublicKey.size == PublicIdentity.PUBLIC_KEY_BYTES) { "X25519 public key must be 32 bytes" }
    }
}

/**
 * Key creation, lookup, hardware-backed protection, and key-first destruction contract.
 * Implemented in-memory for tests (`A1.1`) and with Android Keystore AES-256-GCM in `app-android/` (`A1.3`).
 */
public interface KeyStore {
    public suspend fun getOrCreateIdentity(): PublicIdentity

    public suspend fun hasIdentity(): Boolean

    public suspend fun listDecryptionKeys(): List<DecryptionKeyDescriptor>

    public suspend fun signCanonicalBytes(canonicalBytes: Bytes): Bytes

    /**
     * Performs X25519 scalar multiplication for [keyId] and [ephemeralPublicKey].
     * Caller MUST zeroize the returned 32-byte array immediately after HKDF derivation.
     */
    public suspend fun computeX25519SharedSecret(
        keyId: Bytes,
        ephemeralPublicKey: Bytes,
    ): ByteArray?

    /**
     * Unwraps (or generates and wraps) the random 32-byte SQLCipher database key.
     * Caller MUST zeroize the returned array immediately after opening the database.
     */
    public suspend fun getOrCreateDatabaseKey(): ByteArray

    /**
     * Key-first panic wipe step:
     * Deletes the hardware-backed Android Keystore wrapping key FIRST, zeroizes all in-memory
     * secret key buffers, and removes wrapped key files idempotently.
     */
    public suspend fun destroyAllKeys()
}
