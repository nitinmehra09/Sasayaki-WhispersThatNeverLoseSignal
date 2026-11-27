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
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.rotation.KeyRotationManager
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.service.ServiceError
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.service.WipeState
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
    ): ByteArray {
        val pk = ed25519PublicFromSeed(seed32)
        return sha256(pk + message) + sha256(message + pk)
    }

    override fun ed25519VerifyDetached(
        signature64: ByteArray,
        message: ByteArray,
        publicKey32: ByteArray,
    ): Boolean {
        if (signature64.size != 64 || publicKey32.size != 32) return false
        val expected = sha256(publicKey32 + message) + sha256(message + publicKey32)
        return constantTimeEquals(signature64, expected)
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
    fun `room stores persist display name unread and pending counts`() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val dbName = "ab11_${System.nanoTime()}.db"
            val db1 =
                Room
                    .databaseBuilder(context, OmniMeshDatabase::class.java, dbName)
                    .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                    .allowMainThreadQueries()
                    .build()

            val peerEd = Bytes.copyOf(ByteArray(32) { 0x2A })
            val peerX = Bytes.copyOf(ByteArray(32) { 0x3B })
            val nowMs = 1_795_694_400_000L

            val msgStore1 = RoomMessageStore(db1)
            val queueStore1 = RoomQueueStore(db1)
            val settingsStore1 = RoomSettingsStore(db1)
            settingsStore1.updateDisplayName("Field Ops Alpha")

            val inMsg =
                StoredMessage(
                    msgId = Bytes.copyOf(ByteArray(16) { 0x61 }),
                    conversationPeerEd25519Pk = peerEd,
                    direction = MessageDirection.INBOUND,
                    text = "Unread inbound message",
                    timestamps = MessageTimestamps(nowMs, nowMs + 86_400_000L, nowMs),
                    deliveryStatus = StoredDeliveryStatus.DELIVERED_CONFIRMED,
                    transportsUsed = emptySet(),
                    isRead = false,
                )
            msgStore1.commitVerifiedInboundMessage(inMsg)

            val outMsgId = Bytes.copyOf(ByteArray(16) { 0x62 })
            val outMsg =
                StoredMessage(
                    msgId = outMsgId,
                    conversationPeerEd25519Pk = peerEd,
                    direction = MessageDirection.OUTBOUND,
                    text = "Pending outbound message",
                    timestamps = MessageTimestamps(nowMs + 10L, nowMs + 86_400_000L, nowMs + 10L),
                    deliveryStatus = StoredDeliveryStatus.QUEUED,
                    transportsUsed = emptySet(),
                )
            val qEntry =
                QueueEntry(
                    msgId = outMsgId,
                    msgType = 1,
                    recipientX25519Pk = peerX,
                    isRelayedThirdParty = false,
                    sourcePeerHint = null,
                    createdAtMs = nowMs + 10L,
                    expiresAtMs = nowMs + 86_400_000L,
                    relayExpirySec = (nowMs + 86_400_000L) / 1000L,
                    retryState = QueueRetryState(0, nowMs + 10L, StoredDeliveryStatus.QUEUED),
                )
            queueStore1.enqueueOutboundAtomic(
                outMsg,
                qEntry,
                listOf(StoredWireFragment(outMsgId, 0, 1, Bytes.copyOf(byteArrayOf(0x01, 0x20, 0x01)))),
            )
            db1.close()

            val db2 =
                Room
                    .databaseBuilder(context, OmniMeshDatabase::class.java, dbName)
                    .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                    .allowMainThreadQueries()
                    .build()
            try {
                val msgStore2 = RoomMessageStore(db2)
                val settingsStore2 = RoomSettingsStore(db2)
                assertEquals("Field Ops Alpha", settingsStore2.getSettings().localDisplayName)
                assertEquals(1, msgStore2.observeUnreadCounts().first()[peerEd])
                assertEquals(1, msgStore2.observePendingCountsByPeer().first()[peerEd])

                msgStore2.markConversationRead(peerEd)
                assertEquals(null, msgStore2.observeUnreadCounts().first()[peerEd])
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

    @Test
    fun `Phase 8 AndroidKeyStoreManager rotates identity, persists retired keys, and signs transition`() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val root = File(context.cacheDir, "rot_test_${System.nanoTime()}").apply { mkdirs() }
            val keysDir = File(root, "keys")
            val crypto = TestAndroidCryptoStub()
            val cipher = RecordingAesGcmWrappingCipher(mutableListOf())
            val nowMs = 1_795_694_400_000L

            try {
                val ks1 = AndroidKeyStoreManager(keysDir, crypto, cipher)
                val initial = ks1.getOrCreateIdentity()
                val (rotated, stmt) = ks1.rotateIdentityAndSignStatement(nowMs, nowMs + 86_400_000L)
                assertTrue(initial.keyId != rotated.keyId)
                assertTrue(KeyRotationManager.verifyStatement(crypto, stmt, nowMs + 1_000L))

                // Forged statement fails verification
                val forged = stmt.copy(oldKeySignature = Bytes.copyOf(ByteArray(64) { 0x5A }))
                assertFalse(KeyRotationManager.verifyStatement(crypto, forged, nowMs + 1_000L))

                // Simulate process restart with fresh AndroidKeyStoreManager reading wrapped file
                val ks2 = AndroidKeyStoreManager(keysDir, crypto, cipher)
                assertEquals(rotated, ks2.getOrCreateIdentity())
                val keysAfterRestart = ks2.listDecryptionKeys()
                assertEquals(2, keysAfterRestart.size)
                assertTrue(keysAfterRestart.any { it.keyId == rotated.keyId && it.isPrimary })
                assertTrue(keysAfterRestart.any { it.keyId == initial.keyId && !it.isPrimary })

                val peerEph = Bytes.copyOf(crypto.randomBytes(32))
                assertNotNull(ks2.computeX25519SharedSecret(rotated.keyId, peerEph))
                assertNotNull(ks2.computeX25519SharedSecret(initial.keyId, peerEph))
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun `AndroidDataLayerFactory recovers orphan wipe, wires Room and service, and runs key-first wipe`(): Unit =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val root = File(context.cacheDir, "factory_test_${System.nanoTime()}").apply { mkdirs() }
            val dbName = "factory_test_${System.nanoTime()}.db"
            val dbFile = context.getDatabasePath(dbName)
            val cacheSub = File(root, "cache").apply { mkdirs() }
            val events = mutableListOf<String>()
            val cipher = RecordingAesGcmWrappingCipher(events)
            val crypto = TestAndroidCryptoStub()
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixedClock =
                object : OmniClock {
                    override fun nowWallMs(): Long = 1_795_694_400_000L

                    override fun nowMonotonicMs(): Long = 1_795_694_400_000L
                }

            // Plant orphaned DB file while Keystore master key is absent -> triggers crash-recovery wipe
            dbFile.parentFile?.mkdirs()
            dbFile.writeText("stale-orphan-before-restart")

            val layer =
                AndroidDataLayerFactory.create(
                    context = context,
                    scope = serviceScope,
                    localTransports = emptyList(),
                    config =
                        AndroidDataLayerConfig(
                            crypto = crypto,
                            clock = fixedClock,
                            wrappingCipher = cipher,
                            databaseOpener = { ctx, _, _ ->
                                Room
                                    .databaseBuilder(ctx, OmniMeshDatabase::class.java, dbName)
                                    .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                                    .allowMainThreadQueries()
                                    .build()
                            },
                            noBackupDir = root,
                            databaseFile = dbFile,
                            cacheDir = cacheSub,
                            initialDisplayName = "Field Node",
                            onDatabaseClosed = { events.add("CLOSE_DATABASE") },
                        ),
                )
            try {
                assertTrue(layer.recoveredInterruptedWipe)
                events.clear()

                assertTrue(layer.messagingService.start() is ServiceResult.Success)
                assertEquals(InternetMode.OFF, layer.messagingService.internetConsent.value.mode)

                val peerEd = Bytes.copyOf(ByteArray(32) { 0x1A }).toHexLower()
                val peerX = Bytes.copyOf(ByteArray(32) { 0x2B }).toHexLower()
                val addRes = layer.messagingService.addContactManually("Alice", peerEd, peerX)
                assertTrue(addRes is ServiceResult.Success)
                val contactId = (addRes as ServiceResult.Success).value.id

                val sendRes = layer.messagingService.sendMessage(contactId, "Offline queued message")
                assertTrue(sendRes is ServiceResult.Success)

                val wipeRes = layer.messagingService.requestPanicWipe()
                assertTrue(wipeRes is ServiceResult.Success)
                assertEquals(WipeState.Completed, layer.messagingService.wipeState.value)
                assertEquals(listOf("DELETE_KEYSTORE_KEY", "CLOSE_DATABASE"), events)
                assertFalse(cipher.hasMasterKey())

                val afterWipe = layer.messagingService.sendMessage(contactId, "Should fail")
                assertEquals(ServiceResult.Failure(ServiceError.ServiceWiped), afterWipe)
            } finally {
                serviceScope.cancel()
                layer.database.close()
                context.deleteDatabase(dbName)
                root.deleteRecursively()
            }
            Unit
        }
}
