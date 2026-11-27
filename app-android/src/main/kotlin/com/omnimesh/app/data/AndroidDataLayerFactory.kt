package com.omnimesh.app.data

import android.content.Context
import com.omnimesh.app.data.crypto.LazySodiumAndroidBackend
import com.omnimesh.app.data.db.OmniMeshDatabase
import com.omnimesh.app.data.keystore.AndroidKeyStoreManager
import com.omnimesh.app.data.keystore.AndroidPanicWipeCoordinator
import com.omnimesh.app.data.keystore.HardwareAndroidKeyStoreCipher
import com.omnimesh.app.data.keystore.KeyWrappingCipher
import com.omnimesh.app.data.store.RoomContactStore
import com.omnimesh.app.data.store.RoomMessageStore
import com.omnimesh.app.data.store.RoomQueueStore
import com.omnimesh.app.data.store.RoomSeenCache
import com.omnimesh.app.data.store.RoomSettingsStore
import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.crypto.OmniClock
import com.omnimesh.core.crypto.SystemOmniClock
import com.omnimesh.core.service.CoreMessagingService
import com.omnimesh.core.transport.Transport
import com.omnimesh.transport.nostr.NostrLinkProfile
import com.omnimesh.transport.nostr.NostrTransport
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * Configuration bundle for [AndroidDataLayerFactory.create], keeping production defaults secure
 * while allowing Robolectric/JVM tests to supply deterministic clocks or wrapping ciphers.
 */
public data class AndroidDataLayerConfig(
    val crypto: CryptoBackend? = null,
    val clock: OmniClock = SystemOmniClock,
    val wrappingCipher: KeyWrappingCipher = HardwareAndroidKeyStoreCipher(),
    val databaseOpener: (suspend (Context, KeyStore, File) -> OmniMeshDatabase)? = null,
    val noBackupDir: File? = null,
    val databaseFile: File? = null,
    val cacheDir: File? = null,
    val initialDisplayName: String = "OmniMesh User",
    val nostrProfile: NostrLinkProfile = NostrLinkProfile.STANDARD,
    val allowCleartextWsForTests: Boolean = false,
    val onDatabaseClosed: (() -> Unit)? = null,
)

/**
 * Fully wired Person A Android data & messaging graph ready for Person B's Android UI and
 * foreground service (`B1.3` / `B1.4`).
 */
public class OmniMeshAndroidDataLayer(
    public val database: OmniMeshDatabase,
    public val keyStore: AndroidKeyStoreManager,
    public val messageStore: RoomMessageStore,
    public val queueStore: RoomQueueStore,
    public val seenCache: RoomSeenCache,
    public val contactStore: RoomContactStore,
    public val settingsStore: RoomSettingsStore,
    public val nostrTransport: NostrTransport,
    public val panicWipeCoordinator: AndroidPanicWipeCoordinator,
    public val messagingService: CoreMessagingService,
    public val recoveredInterruptedWipe: Boolean,
)

/**
 * Single-entry production factory wiring Person A's Android data layer (`A1.3` + `A1.4` + `A1.1`):
 * 1. Recovers any power-loss-interrupted Panic Wipe BEFORE opening Room/SQLCipher.
 * 2. Opens SQLCipher-encrypted [OmniMeshDatabase] using a Keystore-wrapped 32-byte key.
 * 3. Wires all five Room stores, [NostrTransport] (default `InternetMode.OFF`),
 *    [AndroidPanicWipeCoordinator] (strict key-first wipe), and [CoreMessagingService].
 */
public object AndroidDataLayerFactory {
    public suspend fun create(
        context: Context,
        scope: CoroutineScope,
        localTransports: List<Transport> = emptyList(),
        config: AndroidDataLayerConfig = AndroidDataLayerConfig(),
    ): OmniMeshAndroidDataLayer {
        val appContext = context.applicationContext ?: context
        val noBackupDir = config.noBackupDir ?: appContext.noBackupFilesDir
        val keysDir = File(noBackupDir, "keys")
        val dbFile = config.databaseFile ?: appContext.getDatabasePath(OmniMeshDatabase.DB_NAME)
        val wipeCacheDir = config.cacheDir ?: File(appContext.cacheDir, "omnimesh_cache").apply { mkdirs() }
        val crypto = config.crypto ?: LazySodiumAndroidBackend()

        val keyStore =
            AndroidKeyStoreManager(
                keysDir = keysDir,
                crypto = crypto,
                wrappingCipher = config.wrappingCipher,
            )

        // Step 1: Finish any crash-interrupted wipe BEFORE opening encrypted database!
        val startupWipeGuard =
            AndroidPanicWipeCoordinator(
                noBackupDir = noBackupDir,
                databaseFile = dbFile,
                cacheDir = wipeCacheDir,
                keyStore = keyStore,
                wrappingCipher = config.wrappingCipher,
                closeDatabase = {},
            )
        val recoveredInterruptedWipe = startupWipeGuard.recoverInterruptedWipeIfNeeded()

        // Step 2: Open SQLCipher Room database & stores
        val opener = config.databaseOpener ?: { ctx, ks, file -> OmniMeshDatabase.openEncrypted(ctx, ks, file) }
        val database = opener(appContext, keyStore, dbFile)
        val messageStore = RoomMessageStore(database)
        val queueStore = RoomQueueStore(database)
        val seenCache = RoomSeenCache(database)
        val contactStore = RoomContactStore(database)
        val settingsStore = RoomSettingsStore(database)

        // Step 3: Wire Nostr transport (hard default InternetMode.OFF) + local transports
        val nostrTransport =
            NostrTransport(
                clock = config.clock,
                allowCleartextWsForTests = config.allowCleartextWsForTests,
                initialProfile = config.nostrProfile,
            )
        val allTransports = localTransports + nostrTransport

        val panicWipeCoordinator =
            AndroidPanicWipeCoordinator(
                noBackupDir = noBackupDir,
                databaseFile = dbFile,
                cacheDir = wipeCacheDir,
                keyStore = keyStore,
                wrappingCipher = config.wrappingCipher,
                closeDatabase = {
                    database.close()
                    config.onDatabaseClosed?.invoke()
                },
                haltTransports = { allTransports.forEach { it.stop() } },
            )

        val messagingService =
            CoreMessagingService(
                crypto = crypto,
                clock = config.clock,
                keyStore = keyStore,
                messageStore = messageStore,
                queueStore = queueStore,
                seenCache = seenCache,
                contactStore = contactStore,
                settingsStore = settingsStore,
                transports = allTransports,
                scope = scope,
                storageFileWiper = { panicWipeCoordinator.cleanupFilesAfterKeyDestruction() },
                initialDisplayName = config.initialDisplayName,
            )

        return OmniMeshAndroidDataLayer(
            database = database,
            keyStore = keyStore,
            messageStore = messageStore,
            queueStore = queueStore,
            seenCache = seenCache,
            contactStore = contactStore,
            settingsStore = settingsStore,
            nostrTransport = nostrTransport,
            panicWipeCoordinator = panicWipeCoordinator,
            messagingService = messagingService,
            recoveredInterruptedWipe = recoveredInterruptedWipe,
        )
    }
}
