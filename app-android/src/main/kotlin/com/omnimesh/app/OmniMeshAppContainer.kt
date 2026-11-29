package com.omnimesh.app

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
import com.omnimesh.core.rotation.KeyRotationStatement
import com.omnimesh.core.routing.OmbImportReport
import com.omnimesh.core.service.ChatMessage
import com.omnimesh.core.service.ContactId
import com.omnimesh.core.service.ContactRecord
import com.omnimesh.core.service.ConversationSummary
import com.omnimesh.core.service.CoreMessagingService
import com.omnimesh.core.service.IdentitySummary
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MeshStatus
import com.omnimesh.core.service.MessageId
import com.omnimesh.core.service.MessagingService
import com.omnimesh.core.service.MessagingServiceContractRules
import com.omnimesh.core.service.ServiceError
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.service.WipeState
import com.omnimesh.core.transport.Transport
import com.omnimesh.core.transport.TransportId
import com.omnimesh.transport.ble.AndroidBleRadioBridge
import com.omnimesh.transport.ble.BleMeshTransport
import com.omnimesh.transport.ble.BleRadioBridge
import com.omnimesh.transport.nostr.NostrLinkProfile
import com.omnimesh.transport.nostr.NostrTransport
import com.omnimesh.transport.wifi.LanAutoMeshTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Injectable factory bundle for [AndroidOmniMeshService] (`B1.3` / `B1.4` real app wiring).
 * Defaults wire Person A's real production Room/SQLCipher, AndroidKeyStore, LazySodium, and
 * Nostr components with Person B's real [BleMeshTransport], while remaining fully testable
 * under Robolectric/JVM without native Android `.so` binaries.
 */
public data class AndroidRuntimeDependencies(
    val appContext: Context,
    val cryptoFactory: () -> CryptoBackend = { LazySodiumAndroidBackend() },
    val wrappingCipherFactory: () -> KeyWrappingCipher = { HardwareAndroidKeyStoreCipher() },
    val bleRadioBridgeFactory: (Context) -> BleRadioBridge = { ctx -> AndroidBleRadioBridge(ctx) },
    val nostrTransportFactory: () -> NostrTransport = { NostrTransport() },
    val extraTransportsFactory: () -> List<Transport> = { emptyList() },
    val databaseOpener: suspend (Context, KeyStore) -> OmniMeshDatabase = { ctx, ks ->
        OmniMeshDatabase.openEncrypted(ctx, ks)
    },
    val clock: OmniClock = SystemOmniClock,
    val noBackupDirProvider: (Context) -> File = { ctx -> ctx.noBackupFilesDir },
    val keysDirProvider: (Context) -> File = { ctx -> AndroidKeyStoreManager.defaultKeysDir(ctx) },
    val databaseFileProvider: (Context) -> File = { ctx -> ctx.getDatabasePath(OmniMeshDatabase.DB_NAME) },
    val cacheDirProvider: (Context) -> File = { ctx -> ctx.cacheDir },
    val onDatabaseClosed: () -> Unit = {},
    val initialDisplayName: String = "OmniMesh User",
)

private class ActiveAndroidSession(
    val crypto: CryptoBackend,
    val keyStore: AndroidKeyStoreManager,
    val database: OmniMeshDatabase,
    val bleTransport: BleMeshTransport,
    val nostrTransport: NostrTransport,
    val coreService: CoreMessagingService,
    val panicWipeCoordinator: AndroidPanicWipeCoordinator,
    val forwarderJobs: List<Job>,
)

/**
 * Real Android runtime container implementing [MessagingService] (`B1.3` + `B1.4`).
 *
 * Bridges Person B's Android lifecycle, BLE adapter, foreground service, and Satellite profile
 * directly to Person A's [CoreMessagingService], [OmniMeshDatabase] (Room + SQLCipher),
 * [AndroidKeyStoreManager], [AndroidPanicWipeCoordinator], and [NostrTransport].
 *
 * Crucially, this wrapper:
 * 1. Runs [AndroidPanicWipeCoordinator.recoverInterruptedWipeIfNeeded] on startup BEFORE opening
 *    the encrypted Room database.
 * 2. Executes strict key-first wipe via [AndroidPanicWipeCoordinator.executePanicWipe] on panic wipe.
 * 3. Re-initializes a fresh Room database and fresh identity cleanly when [start] is called
 *    after a completed wipe ("Device Wiped — Start Fresh").
 */
@OptIn(ExperimentalCoroutinesApi::class)
public class AndroidOmniMeshService(
    private val dependencies: AndroidRuntimeDependencies,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : MessagingService {
    public constructor(context: Context) : this(
        dependencies =
            AndroidRuntimeDependencies(
                appContext = context.applicationContext,
                extraTransportsFactory = { listOf(LanAutoMeshTransport()) },
            ),
    )

    private val lifecycleMutex = Mutex()

    @Volatile
    private var activeSession: ActiveAndroidSession? = null

    @Volatile
    private var desiredLinkProfile: NostrLinkProfile = NostrLinkProfile.STANDARD

    private val activeCoreFlow = MutableStateFlow<CoreMessagingService?>(null)

    private val _localIdentity = MutableStateFlow<IdentitySummary?>(null)
    override val localIdentity: StateFlow<IdentitySummary?> = _localIdentity.asStateFlow()

    private val _conversations = MutableStateFlow<List<ConversationSummary>>(emptyList())
    override val conversations: StateFlow<List<ConversationSummary>> = _conversations.asStateFlow()

    private val _contacts = MutableStateFlow<List<ContactRecord>>(emptyList())
    override val contacts: StateFlow<List<ContactRecord>> = _contacts.asStateFlow()

    private val _messageRequests = MutableStateFlow<List<ContactRecord>>(emptyList())
    override val messageRequests: StateFlow<List<ContactRecord>> = _messageRequests.asStateFlow()

    private val _meshStatus = MutableStateFlow(MeshStatus())
    override val meshStatus: StateFlow<MeshStatus> = _meshStatus.asStateFlow()

    private val _internetConsent = MutableStateFlow(InternetConsentState())
    override val internetConsent: StateFlow<InternetConsentState> = _internetConsent.asStateFlow()

    private val _wipeState = MutableStateFlow<WipeState>(WipeState.Idle)
    override val wipeState: StateFlow<WipeState> = _wipeState.asStateFlow()

    public val activeNostrTransportOrNull: NostrTransport?
        get() = activeSession?.nostrTransport

    public val activeBleTransportOrNull: BleMeshTransport?
        get() = activeSession?.bleTransport

    public val activeCryptoOrNull: CryptoBackend?
        get() = activeSession?.crypto

    public val activeKeyStoreOrNull: KeyStore?
        get() = activeSession?.keyStore

    /**
     * Phase 2 Sneakernet / Animated QR: exports all currently queued non-expired encrypted frames
     * into a signed `.omb` bundle ready for USB/SD export or fountain QR streaming.
     */
    public suspend fun exportPendingOmbBundle(): ServiceResult<ByteArray> =
        withActiveCore { core ->
            runCatching { core.bundleBridge.exportPendingOmbBundle() }.fold(
                onSuccess = { ServiceResult.Success(it) },
                onFailure = { ServiceResult.Failure(ServiceError.InvalidInput(it.message ?: "Export failed")) },
            )
        }

    /**
     * Phase 2 Sneakernet / Animated QR: validates a signed `.omb` bundle, deduplicates frames,
     * and delivers recipient messages directly into chat (or queues relay frames).
     */
    public suspend fun importOmbBundle(
        rawBundle: ByteArray,
        transportId: TransportId = TransportId.SNEAKERNET,
    ): ServiceResult<OmbImportReport> =
        withActiveCore { core ->
            runCatching { core.bundleBridge.importOmbBundle(rawBundle, transportId) }.fold(
                onSuccess = { ServiceResult.Success(it) },
                onFailure = { ServiceResult.Failure(ServiceError.InvalidInput(it.message ?: "Import failed")) },
            )
        }

    /**
     * Ingests a raw encrypted wire frame from an out-of-band transport (Wi-Fi Direct, Audio, LoRa).
     */
    public suspend fun ingestExternalWireFrame(
        transportId: TransportId,
        rawFrame: ByteArray,
        peerHint: String,
    ): ServiceResult<Unit> =
        withActiveCore { core ->
            core.bundleBridge.ingestExternalWireFrame(transportId, rawFrame, peerHint)
            ServiceResult.Success(Unit)
        }

    /**
     * Bridges Phase 7 [com.omnimesh.app.network.SatelliteProfileController] into Person A's
     * live [NostrTransport.setLinkProfile] (`256 B` cap & bridging disabled on slow links).
     */
    public fun applySatelliteSlowLink(isSlowLink: Boolean) {
        scope.launch { setSatelliteSlowLink(isSlowLink) }
    }

    public suspend fun setSatelliteSlowLink(isSlowLink: Boolean) {
        val nextProfile =
            if (isSlowLink) {
                NostrLinkProfile.SATELLITE_SLOW_LINK
            } else {
                NostrLinkProfile.STANDARD
            }
        desiredLinkProfile = nextProfile
        activeSession?.nostrTransport?.setLinkProfile(nextProfile)
    }

    /**
     * Runs a periodic DTN queue retry and Internet Mode auto-off expiration tick (called by
     * [com.omnimesh.app.service.MeshForegroundService] so background retries and auto-off timers execute reliably).
     */
    public suspend fun processDueQueueAndTimers() {
        val session = activeSession ?: return
        session.bleTransport.refreshRadioIfNeeded()
        session.nostrTransport.reconnectIfNeeded()
        session.coreService.router.processDueQueue()
    }

    /**
     * Re-starts BLE advertising/scanning once runtime Bluetooth permissions are granted or
     * Bluetooth is turned on after initial app launch.
     */
    public fun refreshBleRadioAsync() {
        scope.launch {
            val session = activeSession ?: return@launch
            session.bleTransport.refreshRadioIfNeeded()
            session.coreService.router.processDueQueue()
        }
    }

    /**
     * Phase 8 local identity key rotation persisting the retired X25519 key for grace-period decryption
     * and returning the dual-signed [KeyRotationStatement].
     */
    public suspend fun rotateIdentityAndSignStatement(
        issuedAtMs: Long = dependencies.clock.nowWallMs(),
        expiresAtMs: Long = issuedAtMs + KEY_ROTATION_VALIDITY_MS,
    ): KeyRotationStatement? {
        val session = activeSession ?: return null
        val (_, statement) = session.keyStore.rotateIdentityAndSignStatement(issuedAtMs, expiresAtMs)
        val currentName = _localIdentity.value?.displayName ?: dependencies.initialDisplayName
        session.coreService.setDisplayName(currentName)
        return statement
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun start(): ServiceResult<Unit> =
        lifecycleMutex.withLock {
            try {
                val session = activeSession ?: bootstrapFreshSessionLocked()
                _wipeState.value = WipeState.Idle
                session.coreService.start()
            } catch (e: Throwable) {
                ServiceResult.Failure(ServiceError.StorageFailure(e.message ?: "Failed to initialize OmniMesh"))
            }
        }

    override suspend fun stop(): ServiceResult<Unit> =
        lifecycleMutex.withLock {
            val session = activeSession
            if (session != null) {
                session.coreService.stop()
            } else {
                ServiceResult.Success(Unit)
            }
        }

    /**
     * Closes the active database and stops transports cleanly (used during controlled teardown/tests).
     */
    public suspend fun shutdownAndCloseDatabase() {
        lifecycleMutex.withLock {
            val session = activeSession ?: return@withLock
            session.coreService.stop()
            session.forwarderJobs.forEach { it.cancel() }
            session.database.close()
            dependencies.onDatabaseClosed()
            activeSession = null
            activeCoreFlow.value = null
        }
    }

    override suspend fun setDisplayName(displayName: String): ServiceResult<IdentitySummary> =
        withActiveCore { it.setDisplayName(displayName) }

    override suspend fun importContactCard(cardPayload: String): ServiceResult<ContactRecord> =
        withActiveCore { it.importContactCard(cardPayload) }

    override suspend fun addContactManually(
        displayName: String,
        ed25519PublicKeyHex: String,
        x25519PublicKeyHex: String,
    ): ServiceResult<ContactRecord> =
        withActiveCore { it.addContactManually(displayName, ed25519PublicKeyHex, x25519PublicKeyHex) }

    override suspend fun markContactVerified(
        contactId: ContactId,
        confirmedFingerprint: String,
    ): ServiceResult<ContactRecord> = withActiveCore { it.markContactVerified(contactId, confirmedFingerprint) }

    override suspend fun acknowledgeKeyChange(
        contactId: ContactId,
        acceptNewKey: Boolean,
    ): ServiceResult<ContactRecord> = withActiveCore { it.acknowledgeKeyChange(contactId, acceptNewKey) }

    override suspend fun acceptMessageRequest(contactId: ContactId): ServiceResult<ContactRecord> =
        withActiveCore { it.acceptMessageRequest(contactId) }

    override suspend fun blockContact(contactId: ContactId): ServiceResult<Unit> =
        withActiveCore { it.blockContact(contactId) }

    override suspend fun unblockContact(contactId: ContactId): ServiceResult<Unit> =
        withActiveCore { it.unblockContact(contactId) }

    override fun observeMessages(contactId: ContactId): Flow<List<ChatMessage>> =
        activeCoreFlow.flatMapLatest { core -> core?.observeMessages(contactId) ?: flowOf(emptyList()) }

    override suspend fun sendMessage(
        contactId: ContactId,
        body: String,
    ): ServiceResult<ChatMessage> = withActiveCore { it.sendMessage(contactId, body) }

    override suspend fun retryMessage(messageId: MessageId): ServiceResult<Unit> =
        withActiveCore { it.retryMessage(messageId) }

    override suspend fun markConversationRead(contactId: ContactId): ServiceResult<Unit> =
        withActiveCore { it.markConversationRead(contactId) }

    override suspend fun clearConversation(contactId: ContactId): ServiceResult<Unit> =
        withActiveCore { it.clearConversation(contactId) }

    override suspend fun clearAllChatHistory(): ServiceResult<Unit> = withActiveCore { it.clearAllChatHistory() }

    override suspend fun setInternetMode(
        mode: InternetMode,
        acknowledgedFirstUseDisclosure: Boolean,
        acknowledgedBridgeDisclosure: Boolean,
        autoOffDurationMillis: Long?,
    ): ServiceResult<InternetConsentState> =
        withActiveCore {
            it.setInternetMode(
                mode = mode,
                acknowledgedFirstUseDisclosure = acknowledgedFirstUseDisclosure,
                acknowledgedBridgeDisclosure = acknowledgedBridgeDisclosure,
                autoOffDurationMillis = autoOffDurationMillis,
            )
        }

    override suspend fun disableInternetImmediately(): ServiceResult<Unit> =
        withActiveCore { it.disableInternetImmediately() }

    override suspend fun updateNostrRelays(relayUrls: List<String>): ServiceResult<List<String>> =
        withActiveCore { it.updateNostrRelays(relayUrls) }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun requestPanicWipe(): ServiceResult<Unit> =
        lifecycleMutex.withLock {
            _wipeState.value = WipeState.Wiping
            try {
                val session = activeSession
                if (session != null) {
                    session.forwarderJobs.forEach { it.cancel() }
                    session.panicWipeCoordinator.executePanicWipe()
                } else {
                    createStandaloneWipeCoordinator().executePanicWipe()
                }
                clearWipedSessionStateLocked()
                ServiceResult.Success(Unit)
            } catch (e: Exception) {
                _wipeState.value = WipeState.Failed(e.message ?: "Panic wipe failed")
                ServiceResult.Failure(ServiceError.StorageFailure(e.message ?: "Panic wipe failed"))
            }
        }

    private suspend fun bootstrapFreshSessionLocked(): ActiveAndroidSession {
        val ctx = dependencies.appContext
        val crypto = dependencies.cryptoFactory()
        val wrappingCipher = dependencies.wrappingCipherFactory()
        val keyStore = AndroidKeyStoreManager(dependencies.keysDirProvider(ctx), crypto, wrappingCipher)

        // Strict crash-recovery invariant: finish any interrupted wipe BEFORE opening the database.
        val startupWipeCoordinator =
            AndroidPanicWipeCoordinator(
                noBackupDir = dependencies.noBackupDirProvider(ctx),
                databaseFile = dependencies.databaseFileProvider(ctx),
                cacheDir = dependencies.cacheDirProvider(ctx),
                keyStore = keyStore,
                wrappingCipher = wrappingCipher,
                closeDatabase = {},
            )
        startupWipeCoordinator.recoverInterruptedWipeIfNeeded()

        val db = dependencies.databaseOpener(ctx, keyStore)
        val bleTransport = BleMeshTransport(dependencies.bleRadioBridgeFactory(ctx))
        val nostrTransport = dependencies.nostrTransportFactory()
        val extraTransports = dependencies.extraTransportsFactory()
        nostrTransport.setLinkProfile(desiredLinkProfile)
        val settingsStore = RoomSettingsStore(db)
        val initialSettings = settingsStore.getSettings()
        if (initialSettings.nostrRelayUrls.isEmpty() && !initialSettings.internetDisclosureAccepted) {
            settingsStore.updateNostrRelays(MessagingServiceContractRules.DEFAULT_SEED_NOSTR_RELAYS)
        }
        val core =
            CoreMessagingService(
                crypto = crypto,
                clock = dependencies.clock,
                keyStore = keyStore,
                messageStore = RoomMessageStore(db),
                queueStore = RoomQueueStore(db),
                seenCache = RoomSeenCache(db),
                contactStore = RoomContactStore(db),
                settingsStore = settingsStore,
                transports = listOf(bleTransport, nostrTransport) + extraTransports,
                scope = scope,
                initialDisplayName = dependencies.initialDisplayName,
            )

        val liveWipeCoordinator =
            AndroidPanicWipeCoordinator(
                noBackupDir = dependencies.noBackupDirProvider(ctx),
                databaseFile = dependencies.databaseFileProvider(ctx),
                cacheDir = dependencies.cacheDirProvider(ctx),
                keyStore = keyStore,
                wrappingCipher = wrappingCipher,
                closeDatabase = {
                    db.close()
                    dependencies.onDatabaseClosed()
                },
                haltTransports = { core.stop() },
            )

        val jobs = attachFlowForwarders(core)
        val session =
            ActiveAndroidSession(
                crypto = crypto,
                keyStore = keyStore,
                database = db,
                bleTransport = bleTransport,
                nostrTransport = nostrTransport,
                coreService = core,
                panicWipeCoordinator = liveWipeCoordinator,
                forwarderJobs = jobs,
            )
        activeSession = session
        activeCoreFlow.value = core
        return session
    }

    private fun attachFlowForwarders(core: CoreMessagingService): List<Job> =
        listOf(
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                core.localIdentity.collect { _localIdentity.value = it }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                core.conversations.collect { _conversations.value = it }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                core.contacts.collect { _contacts.value = it }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                core.messageRequests.collect { _messageRequests.value = it }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                core.meshStatus.collect { _meshStatus.value = it }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                core.internetConsent.collect { _internetConsent.value = it }
            },
        )

    private fun createStandaloneWipeCoordinator(): AndroidPanicWipeCoordinator {
        val ctx = dependencies.appContext
        val crypto = dependencies.cryptoFactory()
        val wrappingCipher = dependencies.wrappingCipherFactory()
        val keyStore = AndroidKeyStoreManager(dependencies.keysDirProvider(ctx), crypto, wrappingCipher)
        return AndroidPanicWipeCoordinator(
            noBackupDir = dependencies.noBackupDirProvider(ctx),
            databaseFile = dependencies.databaseFileProvider(ctx),
            cacheDir = dependencies.cacheDirProvider(ctx),
            keyStore = keyStore,
            wrappingCipher = wrappingCipher,
            closeDatabase = dependencies.onDatabaseClosed,
        )
    }

    private fun clearWipedSessionStateLocked() {
        activeSession = null
        activeCoreFlow.value = null
        _localIdentity.value = null
        _conversations.value = emptyList()
        _contacts.value = emptyList()
        _messageRequests.value = emptyList()
        _meshStatus.value = MeshStatus()
        _internetConsent.value = InternetConsentState(mode = InternetMode.OFF)
        _wipeState.value = WipeState.Completed
    }

    private suspend fun <T> withActiveCore(
        block: suspend (CoreMessagingService) -> ServiceResult<T>,
    ): ServiceResult<T> {
        val core = activeSession?.coreService
        return when {
            _wipeState.value is WipeState.Completed -> ServiceResult.Failure(ServiceError.ServiceWiped)
            core == null -> ServiceResult.Failure(ServiceError.StorageFailure("MessagingService not started"))
            else -> block(core)
        }
    }

    private companion object {
        const val KEY_ROTATION_VALIDITY_MS: Long = 30L * 24L * 3_600_000L
    }
}
