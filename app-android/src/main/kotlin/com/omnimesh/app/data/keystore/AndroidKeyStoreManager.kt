package com.omnimesh.app.data.keystore

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.DecryptionKeyDescriptor
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.crypto.PublicIdentity
import com.omnimesh.core.rotation.KeyRotationManager
import com.omnimesh.core.rotation.KeyRotationStatement
import com.omnimesh.core.store.Bytes
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.security.KeyStore as JavaKeyStore

/**
 * Hardware-backed wrapping cipher boundary allowing Robolectric/unit verification
 * of exact key-first wipe ordering without requiring a hardware TEE in JVM tests.
 */
public interface KeyWrappingCipher {
    public fun wrap(
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray

    public fun unwrap(
        blob: ByteArray,
        aad: ByteArray,
    ): ByteArray

    public fun hasMasterKey(): Boolean

    public fun deleteMasterKey()
}

/**
 * Direct Android Keystore AES-256-GCM wrapping cipher (replaces deprecated `androidx.security:security-crypto`).
 * Uses StrongBox on API 28+ with graceful fallback to TEE-backed AndroidKeyStore.
 */
public class HardwareAndroidKeyStoreCipher(
    private val keyAlias: String = MASTER_KEY_ALIAS,
) : KeyWrappingCipher {
    private fun loadKeyStore(): JavaKeyStore = JavaKeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = loadKeyStore()
        (ks.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return generateKey(useStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
    }

    private fun generateKey(useStrongBox: Boolean): SecretKey {
        val builder =
            KeyGenParameterSpec
                .Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
        if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        return try {
            generator.init(builder.build())
            generator.generateKey()
        } catch (e: StrongBoxUnavailableException) {
            if (useStrongBox) generateKey(useStrongBox = false) else throw e
        }
    }

    override fun wrap(
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val key = getOrCreateSecretKey()
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val iv = cipher.iv
        require(iv.size == GCM_IV_BYTES) { "Expected 12-byte GCM IV" }
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(1 + GCM_IV_BYTES + ciphertext.size).apply {
            this[0] = BLOB_VERSION
            System.arraycopy(iv, 0, this, 1, GCM_IV_BYTES)
            System.arraycopy(ciphertext, 0, this, 1 + GCM_IV_BYTES, ciphertext.size)
        }
    }

    override fun unwrap(
        blob: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(blob.size > 1 + GCM_IV_BYTES + 16 && blob[0] == BLOB_VERSION) { "Invalid wrapped key blob" }
        val ks = loadKeyStore()
        val key = (ks.getKey(keyAlias, null) as? SecretKey) ?: error("Master wrapping key missing")
        val iv = blob.copyOfRange(1, 1 + GCM_IV_BYTES)
        val ciphertext = blob.copyOfRange(1 + GCM_IV_BYTES, blob.size)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    override fun hasMasterKey(): Boolean = loadKeyStore().containsAlias(keyAlias)

    override fun deleteMasterKey() {
        val ks = loadKeyStore()
        if (ks.containsAlias(keyAlias)) {
            ks.deleteEntry(keyAlias)
        }
    }

    public companion object {
        public const val MASTER_KEY_ALIAS: String = "omnimesh.master.wrap.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val BLOB_VERSION: Byte = 0x01
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}

/**
 * Android [KeyStore] implementation storing wrapped `db_key.wrap` and `identity_keys.wrap`
 * inside `noBackupFilesDir/keys/` and enforcing strict key-first destruction on Panic Wipe (`A1.3`).
 */
public class AndroidKeyStoreManager(
    private val keysDir: File,
    private val crypto: CryptoBackend,
    private val wrappingCipher: KeyWrappingCipher = HardwareAndroidKeyStoreCipher(),
) : KeyStore {
    private val mutex = Mutex()
    private val dbKeyFile: File = File(keysDir, "db_key.wrap")
    private val identityFile: File = File(keysDir, "identity_keys.wrap")

    private class CachedIdentity(
        val publicIdentity: PublicIdentity,
        val ed25519Seed: ByteArray,
        val x25519Sk: ByteArray,
        val retiredX25519: Map<Bytes, Pair<Bytes, ByteArray>> = emptyMap(),
    )

    private var cachedIdentity: CachedIdentity? = null

    override suspend fun getOrCreateIdentity(): PublicIdentity =
        mutex.withLock {
            loadOrCreateIdentityLocked().publicIdentity
        }

    override suspend fun hasIdentity(): Boolean =
        mutex.withLock {
            wrappingCipher.hasMasterKey() && identityFile.exists()
        }

    override suspend fun listDecryptionKeys(): List<DecryptionKeyDescriptor> =
        mutex.withLock {
            val id = loadOrCreateIdentityLocked()
            buildList {
                add(
                    DecryptionKeyDescriptor(
                        id.publicIdentity.keyId,
                        id.publicIdentity.x25519PublicKey,
                        isPrimary = true,
                    ),
                )
                for ((kid, pair) in id.retiredX25519) {
                    add(DecryptionKeyDescriptor(kid, pair.first, isPrimary = false))
                }
            }
        }

    override suspend fun signCanonicalBytes(canonicalBytes: Bytes): Bytes =
        mutex.withLock {
            val id = loadOrCreateIdentityLocked()
            Bytes.copyOf(crypto.ed25519SignDetached(canonicalBytes.toByteArray(), id.ed25519Seed))
        }

    override suspend fun computeX25519SharedSecret(
        keyId: Bytes,
        ephemeralPublicKey: Bytes,
    ): ByteArray? =
        mutex.withLock {
            val id = loadOrCreateIdentityLocked()
            val sk =
                when {
                    id.publicIdentity.keyId == keyId -> id.x25519Sk
                    else -> id.retiredX25519[keyId]?.second
                } ?: return@withLock null
            crypto.x25519ScalarMult(sk, ephemeralPublicKey.toByteArray())
        }

    override suspend fun getOrCreateDatabaseKey(): ByteArray =
        mutex.withLock {
            if (dbKeyFile.exists() && wrappingCipher.hasMasterKey()) {
                return@withLock wrappingCipher.unwrap(dbKeyFile.readBytes(), AAD_DB_KEY)
            }
            val rawKey = crypto.randomBytes(32)
            try {
                writeAtomically(dbKeyFile, wrappingCipher.wrap(rawKey, AAD_DB_KEY))
                rawKey.copyOf()
            } finally {
                crypto.zeroize(rawKey)
            }
        }

    /**
     * Phase 8 local identity rotation: generates fresh Ed25519 + X25519 keys, moves the previous
     * X25519 key into persisted `retiredX25519` for grace-period decryption, atomically re-wraps
     * `identity_keys.wrap`, and zeroizes the retiring Ed25519 seed.
     */
    public suspend fun rotateIdentity(): Pair<PublicIdentity, PublicIdentity> =
        mutex.withLock {
            val (oldPub, newPub, _) = rotateIdentityLocked(signStatement = false, issuedAtMs = 0L, expiresAtMs = 0L)
            oldPub to newPub
        }

    /**
     * Phase 8 local identity rotation with dual-signed [KeyRotationStatement] created BEFORE the
     * retiring Ed25519 seed is zeroized, preserving `VERIFIED` trust for contacts who receive it.
     */
    public suspend fun rotateIdentityAndSignStatement(
        issuedAtMs: Long,
        expiresAtMs: Long,
    ): Pair<PublicIdentity, KeyRotationStatement> =
        mutex.withLock {
            val (_, newPub, stmt) =
                rotateIdentityLocked(signStatement = true, issuedAtMs = issuedAtMs, expiresAtMs = expiresAtMs)
            newPub to requireNotNull(stmt)
        }

    private fun rotateIdentityLocked(
        signStatement: Boolean,
        issuedAtMs: Long,
        expiresAtMs: Long,
    ): Triple<PublicIdentity, PublicIdentity, KeyRotationStatement?> {
        val previous = loadOrCreateIdentityLocked()
        val newEdSeed = crypto.ed25519GenerateKeyPair().privateKey
        val newEdPk = crypto.ed25519PublicFromSeed(newEdSeed)
        val newXSk = crypto.x25519GenerateKeyPair().privateKey
        val newXPk = crypto.x25519PublicFromPrivate(newXSk)
        val newKeyId = ProtocolCrypto.deriveKeyId(crypto, newEdPk, newXPk)
        val newPub = PublicIdentity(Bytes.copyOf(newEdPk), Bytes.copyOf(newXPk), newKeyId)

        val statement =
            if (signStatement) {
                KeyRotationManager.createSignedStatement(
                    crypto = crypto,
                    oldEd25519Seed = previous.ed25519Seed,
                    oldKeyId = previous.publicIdentity.keyId,
                    newEd25519Seed = newEdSeed,
                    newX25519Pk = Bytes.copyOf(newXPk),
                    issuedAtMs = issuedAtMs,
                    expiresAtMs = expiresAtMs,
                )
            } else {
                null
            }

        val updatedRetired = LinkedHashMap<Bytes, Pair<Bytes, ByteArray>>(previous.retiredX25519)
        updatedRetired[previous.publicIdentity.keyId] =
            previous.publicIdentity.x25519PublicKey to previous.x25519Sk.copyOf()
        while (updatedRetired.size > MAX_RETIRED_DECRYPTION_KEYS) {
            val oldestKey = updatedRetired.keys.first()
            updatedRetired.remove(oldestKey)?.second?.let { crypto.zeroize(it) }
        }

        val next =
            CachedIdentity(
                publicIdentity = newPub,
                ed25519Seed = newEdSeed,
                x25519Sk = newXSk,
                retiredX25519 = updatedRetired,
            )
        persistIdentityLocked(next)
        crypto.zeroize(previous.ed25519Seed)
        crypto.zeroize(previous.x25519Sk)
        cachedIdentity = next
        return Triple(previous.publicIdentity, newPub, statement)
    }

    private fun persistIdentityLocked(identity: CachedIdentity) {
        val payload = encodeIdentityPayload(identity)
        try {
            writeAtomically(identityFile, wrappingCipher.wrap(payload, AAD_IDENTITY))
        } finally {
            crypto.zeroize(payload)
        }
    }

    /**
     * KEY-FIRST PANIC WIPE:
     * 1. Deletes Android Keystore master wrapping key FIRST.
     * 2. Zeroizes all in-memory key material.
     * 3. Deletes wrapped key files.
     */
    override suspend fun destroyAllKeys() {
        mutex.withLock {
            // Step 1: Destroy hardware wrapping key FIRST!
            wrappingCipher.deleteMasterKey()

            // Step 2: Zeroize in-memory secrets immediately.
            cachedIdentity?.let { id ->
                crypto.zeroize(id.ed25519Seed)
                crypto.zeroize(id.x25519Sk)
                id.retiredX25519.values.forEach { crypto.zeroize(it.second) }
            }
            cachedIdentity = null

            // Step 3: Remove wrapped key files.
            dbKeyFile.delete()
            identityFile.delete()
            keysDir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun loadOrCreateIdentityLocked(): CachedIdentity {
        val loaded =
            cachedIdentity
                ?: if (identityFile.exists() && wrappingCipher.hasMasterKey()) {
                    val plain = wrappingCipher.unwrap(identityFile.readBytes(), AAD_IDENTITY)
                    try {
                        decodeIdentityPayload(plain)
                    } finally {
                        crypto.zeroize(plain)
                    }
                } else {
                    createAndPersistIdentity()
                }
        cachedIdentity = loaded
        return loaded
    }

    private fun createAndPersistIdentity(): CachedIdentity {
        val edSeed = crypto.ed25519GenerateKeyPair().privateKey
        val edPk = crypto.ed25519PublicFromSeed(edSeed)
        val xSk = crypto.x25519GenerateKeyPair().privateKey
        val xPk = crypto.x25519PublicFromPrivate(xSk)
        val keyId = ProtocolCrypto.deriveKeyId(crypto, edPk, xPk)
        val created =
            CachedIdentity(
                publicIdentity = PublicIdentity(Bytes.copyOf(edPk), Bytes.copyOf(xPk), keyId),
                ed25519Seed = edSeed,
                x25519Sk = xSk,
            )
        persistIdentityLocked(created)
        return created
    }

    private fun encodeIdentityPayload(id: CachedIdentity): ByteArray {
        val count = id.retiredX25519.size
        val buf = ByteBuffer.allocate(1 + 32 + 32 + 2 + count * 72).order(ByteOrder.BIG_ENDIAN)
        buf.put(1.toByte())
        buf.put(id.ed25519Seed)
        buf.put(id.x25519Sk)
        buf.putShort(count.toShort())
        for ((kid, pair) in id.retiredX25519) {
            buf.put(kid.toByteArray())
            buf.put(pair.first.toByteArray())
            buf.put(pair.second)
        }
        return buf.array()
    }

    private fun decodeIdentityPayload(plain: ByteArray): CachedIdentity {
        val buf = ByteBuffer.wrap(plain).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get().toInt()
        require(version == 1) { "Unsupported identity blob version: $version" }
        val edSeed = ByteArray(32).also { buf.get(it) }
        val xSk = ByteArray(32).also { buf.get(it) }
        val retiredCount = buf.getShort().toInt() and 0xFFFF
        val retired = LinkedHashMap<Bytes, Pair<Bytes, ByteArray>>()
        repeat(retiredCount) {
            val kid = ByteArray(8).also { buf.get(it) }
            val pk = ByteArray(32).also { buf.get(it) }
            val sk = ByteArray(32).also { buf.get(it) }
            retired[Bytes.copyOf(kid)] = Bytes.copyOf(pk) to sk
        }
        val edPk = crypto.ed25519PublicFromSeed(edSeed)
        val xPk = crypto.x25519PublicFromPrivate(xSk)
        val keyId = ProtocolCrypto.deriveKeyId(crypto, edPk, xPk)
        return CachedIdentity(
            publicIdentity = PublicIdentity(Bytes.copyOf(edPk), Bytes.copyOf(xPk), keyId),
            ed25519Seed = edSeed,
            x25519Sk = xSk,
            retiredX25519 = retired,
        )
    }

    private fun writeAtomically(
        target: File,
        bytes: ByteArray,
    ) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    public companion object {
        private val AAD_DB_KEY = "omnimesh.wrap.dbkey.v1".toByteArray(Charsets.US_ASCII)
        private val AAD_IDENTITY = "omnimesh.wrap.identity.v1".toByteArray(Charsets.US_ASCII)
        public const val MAX_RETIRED_DECRYPTION_KEYS: Int = 4

        public fun defaultKeysDir(context: Context): File = File(context.noBackupFilesDir, "keys")
    }
}

/**
 * Crash-safe Key-First Panic Wipe Coordinator (`docs/storage-and-keystore-contract.md` §4.2).
 */
public class AndroidPanicWipeCoordinator(
    private val noBackupDir: File,
    private val databaseFile: File,
    private val cacheDir: File,
    private val keyStore: KeyStore,
    private val wrappingCipher: KeyWrappingCipher,
    private val closeDatabase: suspend () -> Unit,
    private val haltTransports: suspend () -> Unit = {},
) {
    private val sentinelFile: File = File(noBackupDir, ".wipe_in_progress")

    public suspend fun executePanicWipe() {
        // Step 1: Immediately halt transports & internet sockets
        haltTransports()

        // Step 2: Write crash-recovery sentinel & delete Keystore master key FIRST
        noBackupDir.mkdirs()
        sentinelFile.writeText("wiping")
        keyStore.destroyAllKeys()

        // Step 3: Close Room/SQLCipher DB and remove all encrypted files
        cleanupFilesAfterKeyDestruction()
    }

    /**
     * Runs on startup before opening the encrypted database: finishes cleanup if a previous
     * wipe was interrupted by power loss after Step 2 (master key deleted, files still present).
     */
    public suspend fun recoverInterruptedWipeIfNeeded(): Boolean {
        val orphanedDb = databaseFile.exists() && !wrappingCipher.hasMasterKey()
        if (!sentinelFile.exists() && !orphanedDb) {
            return false
        }
        keyStore.destroyAllKeys()
        cleanupFilesAfterKeyDestruction()
        return true
    }

    /**
     * Closes the Room/SQLCipher database and removes all encrypted storage files, WAL/SHM journals,
     * wrapped key files, caches, and the crash-recovery sentinel. Intended to run ONLY AFTER
     * [KeyStore.destroyAllKeys] has deleted the Android Keystore master wrapping key.
     */
    public suspend fun cleanupFilesAfterKeyDestruction() {
        closeDatabase()
        databaseFile.delete()
        File("${databaseFile.path}-wal").delete()
        File("${databaseFile.path}-shm").delete()
        File(noBackupDir, "keys").deleteRecursively()
        cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        sentinelFile.delete()
    }
}
