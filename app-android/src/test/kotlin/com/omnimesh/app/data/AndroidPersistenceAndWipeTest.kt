package com.omnimesh.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.omnimesh.app.data.db.OmniMeshDatabase
import com.omnimesh.app.data.keystore.AndroidKeyStoreManager
import com.omnimesh.app.data.keystore.AndroidPanicWipeCoordinator
import com.omnimesh.app.data.keystore.KeyWrappingCipher
import com.omnimesh.app.data.store.RoomContactStore
import com.omnimesh.app.data.store.RoomMessageStore
import com.omnimesh.app.data.store.RoomQueueStore
import com.omnimesh.app.data.store.RoomSeenCache
import com.omnimesh.app.data.store.RoomSettingsStore
import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyPairBytes
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactTrustState
import com.omnimesh.core.store.MessageTimestamps
import com.omnimesh.core.store.PartialAssemblyMeta
import com.omnimesh.core.store.PartialFrameHeader
import com.omnimesh.core.store.QueueEntry
import com.omnimesh.core.store.QueueRetryState
import com.omnimesh.core.store.SeenLookupResult
import com.omnimesh.core.store.StoredContact
import com.omnimesh.core.store.StoredDeliveryStatus
import com.omnimesh.core.store.StoredMessage
import com.omnimesh.core.store.StoredWireFragment
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class RecordingAesGcmWrappingCipher(
    private val events: MutableList<String>,
) : KeyWrappingCipher {
    private var key: SecretKey? = null

    private fun ensureKey(): SecretKey =
        key ?: KeyGenerator
            .getInstance("AES")
            .apply { init(256) }
            .generateKey()
            .also { key = it }

    override fun wrap(
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, ensureKey(), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext)
        return byteArrayOf(0x01) + iv + ct
    }

    override fun unwrap(
        blob: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val active = key ?: error("Master key destroyed")
        val iv = blob.copyOfRange(1, 13)
        val ct = blob.copyOfRange(13, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, active, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ct)
    }

    override fun hasMasterKey(): Boolean = key != null

    override fun deleteMasterKey() {
        events.add("DELETE_KEYSTORE_KEY")
        key = null
    }
}

private class TestAndroidCryptoStub : CryptoBackend {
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
    ): ByteArray = ByteArray(64)

    override fun ed25519VerifyDetached(
        signature64: ByteArray,
        message: ByteArray,
        publicKey32: ByteArray,
    ): Boolean = true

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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidPersistenceAndWipeTest {
    @Test
    fun `room stores persist save-before-send queue, partial fragments, settings, and contacts across restart`() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val dbName = "test_restart_${System.nanoTime()}.db"
            val db1 =
                Room
                    .databaseBuilder(context, OmniMeshDatabase::class.java, dbName)
                    .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                    .allowMainThreadQueries()
                    .build()

            val msgStore1 = RoomMessageStore(db1)
            val queueStore1 = RoomQueueStore(db1)
            val seenCache1 = RoomSeenCache(db1)
            val contactStore1 = RoomContactStore(db1)
            val settingsStore1 = RoomSettingsStore(db1)

            val peerEd = Bytes.copyOf(ByteArray(32) { 0x22 })
            val peerX = Bytes.copyOf(ByteArray(32) { 0x33 })
            val peerKid = Bytes.copyOf(ByteArray(8) { 0x44 })
            val msgId = Bytes.copyOf(ByteArray(16) { 0x55 })
            val nowMs = 1_795_694_400_000L

            contactStore1.upsertContact(
                StoredContact(peerEd, peerX, peerKid, "Bob", ContactTrustState.UNVERIFIED, "AAAAA-BBBBB", nowMs),
            )
            contactStore1.markVerified(peerEd, nowMs + 10L)
            settingsStore1.updateNostrRelays(listOf("wss://relay.example.org"))

            val outMsg =
                StoredMessage(
                    msgId = msgId,
                    conversationPeerEd25519Pk = peerEd,
                    direction = MessageDirection.OUTBOUND,
                    text = "Survives restart",
                    timestamps = MessageTimestamps(nowMs, nowMs + 86_400_000L, nowMs),
                    deliveryStatus = StoredDeliveryStatus.QUEUED,
                    transportsUsed = emptySet(),
                )
            val qEntry =
                QueueEntry(
                    msgId = msgId,
                    msgType = 1,
                    recipientX25519Pk = peerX,
                    isRelayedThirdParty = false,
                    sourcePeerHint = null,
                    createdAtMs = nowMs,
                    expiresAtMs = nowMs + 86_400_000L,
                    relayExpirySec = (nowMs + 86_400_000L) / 1000L,
                    retryState = QueueRetryState(1, nowMs + 60_000L, StoredDeliveryStatus.QUEUED),
                )
            val frag = StoredWireFragment(msgId, 0, 1, Bytes.copyOf(byteArrayOf(0x01, 0x20, 0x01)))
            queueStore1.enqueueOutboundAtomic(outMsg, qEntry, listOf(frag))

            // Persist a partial inbound fragment before restart
            val partialId = Bytes.copyOf(ByteArray(16) { 0x66 })
            msgStore1.upsertPartialFragment(
                PartialAssemblyMeta(
                    msgId = partialId,
                    header = PartialFrameHeader(1, 1, 0, 2, 568, (nowMs + 86_400_000L) / 1000L),
                    sourceNeighborKey = "ble:p1",
                    firstSeenWallMs = nowMs,
                    timeoutAtWallMs = nowMs + 600_000L,
                    receivedBitmap = 0,
                ),
                fragIndex = 0,
                fragPayload = Bytes.copyOf(byteArrayOf(0xAA.toByte(), 0xBB.toByte())),
            )
            assertEquals(
                SeenLookupResult.New,
                seenCache1.checkAndRecord(msgId, 0, Bytes.copyOf(ByteArray(16) { 0x77 }), nowMs, nowMs + 86_400_000L),
            )

            // Close and reopen DB (simulating process restart!)
            db1.close()
            val db2 =
                Room
                    .databaseBuilder(context, OmniMeshDatabase::class.java, dbName)
                    .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                    .allowMainThreadQueries()
                    .build()
            try {
                val msgStore2 = RoomMessageStore(db2)
                val queueStore2 = RoomQueueStore(db2)
                val seenCache2 = RoomSeenCache(db2)
                val contactStore2 = RoomContactStore(db2)
                val settingsStore2 = RoomSettingsStore(db2)

                queueStore2.recoverAfterRestart(nowMs + 5_000L)
                val due = queueStore2.listDueEntries(nowMs + 5_000L)
                assertEquals(1, due.size)
                assertEquals(msgId, due[0].msgId)
                assertEquals(1, queueStore2.getFragments(msgId).size)
                assertNotNull(msgStore2.getPartialMeta(partialId))
                assertEquals(1, msgStore2.getAllPartialFragments(partialId).size)
                assertEquals(ContactTrustState.VERIFIED, contactStore2.getByEd25519Pk(peerEd)?.trustState)
                assertEquals(listOf("wss://relay.example.org"), settingsStore2.getSettings().nostrRelayUrls)
                assertEquals(InternetMode.OFF, settingsStore2.getSettings().internetMode)
                assertEquals(
                    SeenLookupResult.Conflict,
                    seenCache2.checkAndRecord(
                        msgId,
                        0,
                        Bytes.copyOf(ByteArray(16) { 0x99.toByte() }),
                        nowMs + 5_000L,
                        nowMs + 86_400_000L,
                    ),
                )
            } finally {
                db2.close()
                context.deleteDatabase(dbName)
            }
        }

    @Test
    fun `panic wipe deletes keystore master wrapping key BEFORE closing database and removing files`() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val root = File(context.cacheDir, "wipe_test_${System.nanoTime()}").apply { mkdirs() }
            val keysDir = File(root, "keys")
            val dbFile = File(root, "omnimesh.db").apply { writeText("encrypted-db-bytes") }
            val cacheSub = File(root, "cache").apply { mkdirs() }
            File(cacheSub, "temp.dat").writeText("cached")

            val events = mutableListOf<String>()
            val cipher = RecordingAesGcmWrappingCipher(events)
            val ks = AndroidKeyStoreManager(keysDir, TestAndroidCryptoStub(), cipher)

            val dbKey1 = ks.getOrCreateDatabaseKey()
            val dbKey2 = ks.getOrCreateDatabaseKey()
            assertArrayEquals(dbKey1, dbKey2)
            assertTrue(ks.hasIdentity().not())
            ks.getOrCreateIdentity()
            assertTrue(ks.hasIdentity())

            val coordinator =
                AndroidPanicWipeCoordinator(
                    noBackupDir = root,
                    databaseFile = dbFile,
                    cacheDir = cacheSub,
                    keyStore = ks,
                    wrappingCipher = cipher,
                    closeDatabase = { events.add("CLOSE_DATABASE") },
                    haltTransports = { events.add("HALT_TRANSPORTS") },
                )

            coordinator.executePanicWipe()

            // STRICT INVARIANT: Halt -> Delete Keystore key FIRST -> Close DB -> Delete files!
            assertEquals(listOf("HALT_TRANSPORTS", "DELETE_KEYSTORE_KEY", "CLOSE_DATABASE"), events)
            assertFalse(cipher.hasMasterKey())
            assertFalse(dbFile.exists())
            assertFalse(keysDir.exists())
            assertFalse(File(root, ".wipe_in_progress").exists())

            // Simulate power loss after key deletion with orphaned DB file still on disk
            dbFile.writeText("orphaned-unreadable-ciphertext")
            assertTrue(coordinator.recoverInterruptedWipeIfNeeded())
            assertFalse(dbFile.exists())
            root.deleteRecursively()
        }
}
