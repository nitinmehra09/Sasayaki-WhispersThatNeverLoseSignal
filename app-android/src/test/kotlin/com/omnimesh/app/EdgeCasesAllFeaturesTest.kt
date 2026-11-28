package com.omnimesh.app

import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.omnimesh.app.data.db.OmniMeshDatabase
import com.omnimesh.app.data.keystore.KeyWrappingCipher
import com.omnimesh.app.nfc.AndroidNfcContactReader
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessagingServiceContractRules
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.transport.TransportId
import com.omnimesh.transport.ble.BleRadioBridge
import com.omnimesh.transport.ble.BleRadioEventListener
import com.omnimesh.transport.ble.BleRadioStartResult
import com.omnimesh.transport.nfc.NfcContactResult
import com.omnimesh.transport.nostr.NostrTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class EdgeCaseWrappingCipher : KeyWrappingCipher {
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
        return byteArrayOf(0x01) + iv + cipher.doFinal(plaintext)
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
        key = null
    }
}

private object OfflineOnlyBleBridge : BleRadioBridge {
    override fun startRadio(
        ephemeralAdvertisingId: ByteArray,
        listener: BleRadioEventListener,
    ): BleRadioStartResult = BleRadioStartResult.RadioDisabled

    override fun stopRadio() = Unit

    override suspend fun writeChunk(
        peerToken: String,
        chunkBytes: ByteArray,
    ): Boolean = false
}

/**
 * Edge-case verification across Clear Chat History + queue cleanup, multi-fragment Sneakernet
 * bundles, default Nostr relay seeding, NFC malformed/oversized rejection, and blocked senders.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EdgeCasesAllFeaturesTest {
    private fun createOfflineNode(
        context: Context,
        rootDir: File,
        dbName: String,
        displayName: String,
    ): AndroidOmniMeshService {
        val deps =
            AndroidRuntimeDependencies(
                appContext = context,
                cryptoFactory = { TestJcaCryptoBackend() },
                wrappingCipherFactory = { EdgeCaseWrappingCipher() },
                bleRadioBridgeFactory = { OfflineOnlyBleBridge },
                nostrTransportFactory = { NostrTransport(allowCleartextWsForTests = true) },
                databaseOpener = { ctx, _ ->
                    Room
                        .databaseBuilder(ctx, OmniMeshDatabase::class.java, dbName)
                        .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                        .allowMainThreadQueries()
                        .build()
                },
                noBackupDirProvider = { rootDir },
                keysDirProvider = { File(rootDir, "keys") },
                databaseFileProvider = { context.getDatabasePath(dbName) },
                cacheDirProvider = { File(rootDir, "cache").apply { mkdirs() } },
                initialDisplayName = displayName,
            )
        return AndroidOmniMeshService(deps)
    }

    @Test
    fun `Clear Chat History removes messages and pending queue for that peer while preserving others and identity`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val roots = List(3) { i -> File(ctx.cacheDir, "clr_${i}_$runId").apply { mkdirs() } }
            val dbs = List(3) { i -> "clr_${i}_$runId.db" }
            val alice = createOfflineNode(ctx, roots[0], dbs[0], "Alice")
            val bob = createOfflineNode(ctx, roots[1], dbs[1], "Bob")
            val carol = createOfflineNode(ctx, roots[2], dbs[2], "Carol")
            val nodes = listOf(alice, bob, carol)
            try {
                nodes.forEach { assertTrue(it.start() is ServiceResult.Success) }
                val idA = requireNotNull(alice.localIdentity.value)
                val idB = requireNotNull(bob.localIdentity.value)
                val idC = requireNotNull(carol.localIdentity.value)

                // Fresh real Android app seeds default relays while staying InternetMode.OFF
                assertEquals(InternetMode.OFF, alice.internetConsent.value.mode)
                assertEquals(
                    MessagingServiceContractRules.DEFAULT_SEED_NOSTR_RELAYS,
                    alice.internetConsent.value.configuredRelays,
                )

                val bobOnA = (alice.importContactCard(idB.contactCardPayload) as ServiceResult.Success).value
                val carolOnA = (alice.importContactCard(idC.contactCardPayload) as ServiceResult.Success).value
                val aliceOnB = (bob.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value
                val aliceOnC = (carol.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value

                assertTrue(alice.sendMessage(bobOnA.id, "Secret for Bob") is ServiceResult.Success)
                assertTrue(alice.sendMessage(carolOnA.id, "Keep for Carol") is ServiceResult.Success)
                assertEquals(1, alice.observeMessages(bobOnA.id).first().size)
                assertEquals(1, alice.observeMessages(carolOnA.id).first().size)

                // Clear ONLY Bob's chat -> Bob's message & pending queue vanish; Carol's stays intact
                assertTrue(alice.clearConversation(bobOnA.id) is ServiceResult.Success)
                withTimeout(2_000L) {
                    while (alice.observeMessages(bobOnA.id).first().isNotEmpty()) delay(20)
                }
                assertEquals(1, alice.observeMessages(carolOnA.id).first().size)

                // Exporting pending .omb after clearing Bob MUST NOT export Bob's deleted message
                val ombAfterClearBob = (alice.exportPendingOmbBundle() as ServiceResult.Success).value
                val bobImport = (bob.importOmbBundle(ombAfterClearBob, TransportId.SNEAKERNET) as ServiceResult.Success)
                val carolImport =
                    (carol.importOmbBundle(ombAfterClearBob, TransportId.SNEAKERNET) as ServiceResult.Success)
                assertEquals(0, bobImport.value.newlyDeliveredMessages)
                assertEquals(1, carolImport.value.newlyDeliveredMessages)
                assertEquals(0, bob.observeMessages(aliceOnB.id).first().size)
                assertEquals("Keep for Carol", carol.observeMessages(aliceOnC.id).first()[0].body)

                // Sending a NEW message to Bob after clearing chat works cleanly
                assertTrue(alice.sendMessage(bobOnA.id, "Fresh hello to Bob") is ServiceResult.Success)
                assertEquals(1, alice.observeMessages(bobOnA.id).first().size)

                // Clear ALL chat history empties every chat & queue while preserving identity & contacts
                assertTrue(alice.clearAllChatHistory() is ServiceResult.Success)
                withTimeout(2_000L) {
                    while (
                        alice.observeMessages(bobOnA.id).first().isNotEmpty() ||
                        alice.observeMessages(carolOnA.id).first().isNotEmpty()
                    ) {
                        delay(20)
                    }
                }
                assertTrue(alice.exportPendingOmbBundle() is ServiceResult.Failure)
                assertEquals(idA.fingerprint, alice.localIdentity.value?.fingerprint)
                assertEquals(2, alice.contacts.value.size)
            } finally {
                nodes.forEach { it.shutdownAndCloseDatabase() }
                dbs.forEach { ctx.deleteDatabase(it) }
                roots.forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `Multi-fragment Sneakernet bundle reassembles large chat and blocked sender drops cleanly`() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val runId = System.nanoTime()
            val rootA = File(ctx.cacheDir, "mfA_$runId").apply { mkdirs() }
            val rootB = File(ctx.cacheDir, "mfB_$runId").apply { mkdirs() }
            val alice = createOfflineNode(ctx, rootA, "mf_a_$runId.db", "Alice")
            val bob = createOfflineNode(ctx, rootB, "mf_b_$runId.db", "Bob")
            try {
                assertTrue(alice.start() is ServiceResult.Success)
                assertTrue(bob.start() is ServiceResult.Success)
                val idA = requireNotNull(alice.localIdentity.value)
                val idB = requireNotNull(bob.localIdentity.value)
                val bobOnA = (alice.importContactCard(idB.contactCardPayload) as ServiceResult.Success).value
                val aliceOnB = (bob.importContactCard(idA.contactCardPayload) as ServiceResult.Success).value

                // Empty queue export fails gracefully without crashing
                assertTrue(alice.exportPendingOmbBundle() is ServiceResult.Failure)

                // Multi-fragment 2,200B message exports multiple wire frames and reassembles cleanly on Bob
                val largeBody = (1..120).joinToString(" ") { "chunk$it-xyz" }
                assertTrue(alice.sendMessage(bobOnA.id, largeBody) is ServiceResult.Success)
                val omb = (alice.exportPendingOmbBundle() as ServiceResult.Success).value
                val report = (bob.importOmbBundle(omb, TransportId.SNEAKERNET) as ServiceResult.Success).value
                assertTrue("Expected multi-fragment bundle (>= 2 frames)", report.validatedFrames >= 2)
                assertEquals(1, report.newlyDeliveredMessages)
                assertEquals(largeBody, bob.observeMessages(aliceOnB.id).first()[0].body)

                // Reimport creates 0 duplicates
                val dupReport = (bob.importOmbBundle(omb, TransportId.SNEAKERNET) as ServiceResult.Success).value
                assertEquals(0, dupReport.newlyDeliveredMessages)

                // Blocked sender's next message is dropped cleanly without entering chat
                assertTrue(bob.blockContact(aliceOnB.id) is ServiceResult.Success)
                assertTrue(alice.clearAllChatHistory() is ServiceResult.Success)
                assertTrue(alice.sendMessage(bobOnA.id, "Should be blocked") is ServiceResult.Success)
                val blockedOmb = (alice.exportPendingOmbBundle() as ServiceResult.Success).value
                val blockedImport =
                    (bob.importOmbBundle(blockedOmb, TransportId.SNEAKERNET) as ServiceResult.Success).value
                assertEquals(0, blockedImport.newlyDeliveredMessages)
                assertEquals(1, bob.observeMessages(aliceOnB.id).first().size)
            } finally {
                alice.shutdownAndCloseDatabase()
                bob.shutdownAndCloseDatabase()
                listOf("mf_a_$runId.db", "mf_b_$runId.db").forEach { ctx.deleteDatabase(it) }
                listOf(rootA, rootB).forEach { it.deleteRecursively() }
            }
        }

    @Test
    fun `NFC reader rejects non-OmniMesh URI and oversized NDEF payloads cleanly`() {
        val foreignNdef = NdefMessage(arrayOf(NdefRecord.createUri("https://example.com/not-omnimesh")))
        val foreignIntent =
            Intent(NfcAdapter.ACTION_NDEF_DISCOVERED).apply {
                putExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, arrayOf(foreignNdef))
            }
        val foreignResult = AndroidNfcContactReader.parseNdefFromIntent(foreignIntent)
        assertTrue("Foreign URI must be rejected", foreignResult is NfcContactResult.Rejected)

        val oversizedPayload = "omnimesh://c/v1/" + "A".repeat(1_200)
        val hugeNdef = NdefMessage(arrayOf(NdefRecord.createUri(oversizedPayload)))
        val hugeIntent =
            Intent(NfcAdapter.ACTION_NDEF_DISCOVERED).apply {
                putExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, arrayOf(hugeNdef))
            }
        val hugeResult = AndroidNfcContactReader.parseNdefFromIntent(hugeIntent)
        assertTrue("Oversized >1KB NFC tag must be rejected", hugeResult is NfcContactResult.Rejected)
    }
}
