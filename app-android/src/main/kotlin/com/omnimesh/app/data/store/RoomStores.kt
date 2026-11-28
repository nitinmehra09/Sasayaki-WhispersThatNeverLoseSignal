package com.omnimesh.app.data.store

import androidx.room.withTransaction
import com.omnimesh.app.data.db.AppSettingsEntity
import com.omnimesh.app.data.db.ContactEntity
import com.omnimesh.app.data.db.DeliveredMarkerEntity
import com.omnimesh.app.data.db.MessageEntity
import com.omnimesh.app.data.db.OmniMeshDatabase
import com.omnimesh.app.data.db.PartialAssemblyEntity
import com.omnimesh.app.data.db.PartialFragmentEntity
import com.omnimesh.app.data.db.QueueEntryEntity
import com.omnimesh.app.data.db.QueueFragmentEntity
import com.omnimesh.app.data.db.SeenCacheEntity
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.store.AppSettings
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.store.ContactStore
import com.omnimesh.core.store.ContactTrustState
import com.omnimesh.core.store.MessageStore
import com.omnimesh.core.store.MessageTimestamps
import com.omnimesh.core.store.PartialAssemblyMeta
import com.omnimesh.core.store.PartialFrameHeader
import com.omnimesh.core.store.QueueEntry
import com.omnimesh.core.store.QueueRetryState
import com.omnimesh.core.store.QueueStore
import com.omnimesh.core.store.SeenCache
import com.omnimesh.core.store.SeenLookupResult
import com.omnimesh.core.store.SettingsStore
import com.omnimesh.core.store.StoredContact
import com.omnimesh.core.store.StoredDeliveryStatus
import com.omnimesh.core.store.StoredMessage
import com.omnimesh.core.store.StoredWireFragment
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Durable Room/SQLCipher implementations of all core storage contracts (`A1.3`).
 */
public class RoomMessageStore(
    private val db: OmniMeshDatabase,
) : MessageStore {
    private val dao = db.messageDao()

    override fun observeConversation(peerEd25519Pk: Bytes): Flow<List<StoredMessage>> =
        dao.observeConversation(peerEd25519Pk.toHexLower()).map { list -> list.map { it.toModel() } }

    override fun observeConversationsSummary(): Flow<List<StoredMessage>> =
        dao.observeAllNonRequests().map { list ->
            list
                .groupBy { it.peerEd25519Hex }
                .values
                .map { thread -> thread.maxBy { it.createdAtMs }.toModel() }
                .sortedByDescending { it.timestamps.createdAtMs }
        }

    override fun observeMessageRequests(): Flow<List<StoredMessage>> =
        dao.observeRequests().map { list -> list.map { it.toModel() } }

    override suspend fun getMessage(msgId: Bytes): StoredMessage? = dao.getById(msgId.toHexLower())?.toModel()

    override suspend fun hasDeliveredMarker(msgId: Bytes): Boolean = dao.countDeliveredMarker(msgId.toHexLower()) > 0

    override suspend fun commitVerifiedInboundMessage(message: StoredMessage): Boolean =
        db.withTransaction {
            val idHex = message.msgId.toHexLower()
            if (dao.countDeliveredMarker(idHex) > 0) return@withTransaction false
            dao.upsert(message.toEntity())
            dao.upsertDeliveredMarker(DeliveredMarkerEntity(idHex, message.timestamps.expiresAtMs))
            dao.deletePartialFragments(idHex)
            dao.deletePartialMeta(idHex)
            true
        }

    override suspend fun commitVerifiedReceipt(
        receiptMsgId: Bytes,
        receiptExpiresAtMs: Long,
        ackedMsgId: Bytes,
        receiptSenderEd25519Pk: Bytes,
        deliveredAtMs: Long,
        viaTransport: TransportKind,
    ): Boolean =
        db.withTransaction {
            val receiptHex = receiptMsgId.toHexLower()
            dao.upsertDeliveredMarker(DeliveredMarkerEntity(receiptHex, receiptExpiresAtMs))
            dao.deletePartialFragments(receiptHex)
            dao.deletePartialMeta(receiptHex)

            val original = dao.getById(ackedMsgId.toHexLower()) ?: return@withTransaction false
            if (original.peerEd25519Hex != receiptSenderEd25519Pk.toHexLower()) return@withTransaction false
            if (original.deliveryStatus == StoredDeliveryStatus.DELIVERED_CONFIRMED.name) return@withTransaction false

            val updatedTransports = parseTransportsCsv(original.transportsUsedCsv) + viaTransport
            dao.upsert(
                original.copy(
                    deliveryStatus = StoredDeliveryStatus.DELIVERED_CONFIRMED.name,
                    transportsUsedCsv = encodeTransportsCsv(updatedTransports),
                    savedAtMs = deliveredAtMs,
                ),
            )
            true
        }

    override suspend fun recordOutboundTransportSend(
        msgId: Bytes,
        transport: TransportKind,
        status: StoredDeliveryStatus,
    ) {
        db.withTransaction {
            val existing = dao.getById(msgId.toHexLower()) ?: return@withTransaction
            if (existing.deliveryStatus == StoredDeliveryStatus.DELIVERED_CONFIRMED.name) return@withTransaction
            val nextStatus =
                if (existing.deliveryStatus == StoredDeliveryStatus.SENT_UNCONFIRMED.name &&
                    status == StoredDeliveryStatus.SENT
                ) {
                    StoredDeliveryStatus.SENT_UNCONFIRMED
                } else {
                    status
                }
            val updatedTransports = parseTransportsCsv(existing.transportsUsedCsv) + transport
            dao.upsert(
                existing.copy(
                    deliveryStatus = nextStatus.name,
                    transportsUsedCsv = encodeTransportsCsv(updatedTransports),
                ),
            )
        }
    }

    override suspend fun markExpired(msgId: Bytes) {
        db.withTransaction {
            val existing = dao.getById(msgId.toHexLower()) ?: return@withTransaction
            if (existing.deliveryStatus != StoredDeliveryStatus.DELIVERED_CONFIRMED.name) {
                dao.upsert(existing.copy(deliveryStatus = StoredDeliveryStatus.EXPIRED.name))
            }
        }
    }

    override suspend fun countActivePartialsForNeighbor(sourceNeighborKey: String): Int =
        dao.countPartialsForNeighbor(sourceNeighborKey)

    override suspend fun countTotalActivePartials(): Int = dao.countAllPartials()

    override suspend fun getPartialMeta(msgId: Bytes): PartialAssemblyMeta? =
        dao.getPartialMeta(msgId.toHexLower())?.toModel()

    override suspend fun upsertPartialFragment(
        meta: PartialAssemblyMeta,
        fragIndex: Int,
        fragPayload: Bytes,
    ): PartialAssemblyMeta? =
        db.withTransaction {
            val idHex = meta.msgId.toHexLower()
            val existing = dao.getPartialMeta(idHex)?.toModel()
            if (existing != null && existing.header != meta.header) return@withTransaction null
            if (existing == null && dao.countAllPartials() >= ProtocolConstants.MAX_TOTAL_INCOMPLETE) {
                dao.findOldestPartialMsgId()?.let { oldest ->
                    dao.deletePartialFragments(oldest)
                    dao.deletePartialMeta(oldest)
                }
            }
            val payloadHex = fragPayload.toHexLower()
            val existingFrag = dao.getPartialFragment(idHex, fragIndex)
            if (existingFrag != null && existingFrag.payloadHex != payloadHex) return@withTransaction null

            dao.upsertPartialFragment(PartialFragmentEntity(idHex, fragIndex, payloadHex))
            val base = existing ?: meta
            val updated = base.copy(receivedBitmap = base.receivedBitmap or (1 shl fragIndex))
            dao.upsertPartialMeta(updated.toEntity())
            updated
        }

    override suspend fun getAllPartialFragments(msgId: Bytes): List<Bytes> =
        dao.getAllPartialFragments(msgId.toHexLower()).map { Bytes.fromHex(it.payloadHex) }

    override suspend fun deletePartial(msgId: Bytes) {
        db.withTransaction {
            val idHex = msgId.toHexLower()
            dao.deletePartialFragments(idHex)
            dao.deletePartialMeta(idHex)
        }
    }

    override suspend fun pruneExpiredPartials(nowWallMs: Long): Int =
        db.withTransaction {
            val expiredIds = dao.findExpiredPartialIds(nowWallMs)
            for (idHex in expiredIds) {
                dao.deletePartialFragments(idHex)
                dao.deletePartialMeta(idHex)
            }
            expiredIds.size
        }

    override suspend fun pruneExpiredDeliveredMarkers(nowWallMs: Long): Int =
        dao.deleteExpiredDeliveredMarkers(nowWallMs - ProtocolConstants.CLOCK_SKEW_GRACE_MS)

    override suspend fun markConversationRead(peerEd25519Pk: Bytes) {
        dao.markConversationRead(peerEd25519Pk.toHexLower())
    }

    override suspend fun clearConversation(peerEd25519Pk: Bytes) {
        dao.deleteConversationMessages(peerEd25519Pk.toHexLower())
    }

    override suspend fun clearAllMessages() {
        dao.deleteAllMessages()
    }

    override fun observeUnreadCounts(): Flow<Map<Bytes, Int>> =
        dao.observeAllNonRequests().map { list ->
            list
                .filter { it.direction == MessageDirection.INBOUND.name && !it.isRead }
                .groupingBy { Bytes.fromHex(it.peerEd25519Hex) }
                .eachCount()
        }

    override fun observePendingCountsByPeer(): Flow<Map<Bytes, Int>> =
        dao.observeAllNonRequests().map { list ->
            list
                .filter { it.direction == MessageDirection.OUTBOUND.name && it.deliveryStatus in PENDING_STATUS_NAMES }
                .groupingBy { Bytes.fromHex(it.peerEd25519Hex) }
                .eachCount()
        }

    private companion object {
        val PENDING_STATUS_NAMES =
            setOf(
                StoredDeliveryStatus.QUEUED.name,
                StoredDeliveryStatus.SENT.name,
                StoredDeliveryStatus.SENT_UNCONFIRMED.name,
            )
    }
}

public class RoomQueueStore(
    private val db: OmniMeshDatabase,
) : QueueStore {
    private val queueDao = db.queueDao()
    private val messageDao = db.messageDao()

    override suspend fun enqueueOutboundAtomic(
        chatMessage: StoredMessage?,
        entry: QueueEntry,
        fragments: List<StoredWireFragment>,
    ) {
        db.withTransaction {
            if (chatMessage != null) {
                messageDao.upsert(chatMessage.toEntity())
            }
            val keyHex = entry.msgId.toHexLower()
            queueDao.upsertEntry(entry.toEntity(keyHex))
            queueDao.upsertFragments(fragments.map { it.toEntity(keyHex) })
        }
    }

    override suspend fun enqueueRelayFrame(
        entry: QueueEntry,
        fragment: StoredWireFragment,
    ): Boolean =
        db.withTransaction {
            if (queueDao.countRelayedEntries() >= ProtocolConstants.MAX_RELAY_QUEUE_FRAMES) {
                queueDao.findOldestRelayKey()?.let { oldest ->
                    queueDao.deleteFragments(oldest)
                    queueDao.deleteEntry(oldest)
                }
            }
            val keyHex = entry.msgId.toHexLower() + "%02x".format(fragment.fragIndex)
            queueDao.upsertEntry(entry.toEntity(keyHex))
            queueDao.upsertFragments(listOf(fragment.toEntity(keyHex)))
            true
        }

    override suspend fun listDueEntries(
        nowWallMs: Long,
        limit: Int,
    ): List<QueueEntry> = queueDao.listDueEntries(nowWallMs, limit).map { it.toModel() }

    override suspend fun listPendingEntries(
        nowWallMs: Long,
        limit: Int,
    ): List<QueueEntry> = queueDao.listPendingEntries(nowWallMs, limit).map { it.toModel() }

    override suspend fun getFragments(msgId: Bytes): List<StoredWireFragment> =
        queueDao.getFragments(msgId.toHexLower()).map { it.toModel() }

    override suspend fun recordRetryScheduled(
        msgId: Bytes,
        retryState: QueueRetryState,
    ) {
        queueDao.updateRetry(
            entryKeyHex = msgId.toHexLower(),
            attempts = retryState.attemptCount,
            nextRetryAtMs = retryState.nextRetryAtMs,
            status = retryState.status.name,
        )
    }

    override suspend fun triggerImmediateRetryForPending(nowWallMs: Long) {
        queueDao.resetAllRetryTimers(nowWallMs)
    }

    override suspend fun completeAndRemove(msgId: Bytes) {
        db.withTransaction {
            val keyHex = msgId.toHexLower()
            queueDao.deleteFragments(keyHex)
            queueDao.deleteEntry(keyHex)
        }
    }

    override suspend fun deleteOwnEntriesForRecipient(recipientX25519Pk: Bytes) {
        db.withTransaction {
            val keys = queueDao.findOwnKeysForRecipient(recipientX25519Pk.toHexLower())
            for (keyHex in keys) {
                queueDao.deleteFragments(keyHex)
                queueDao.deleteEntry(keyHex)
            }
        }
    }

    override suspend fun deleteAllOwnEntries() {
        db.withTransaction {
            val keys = queueDao.findAllOwnKeys()
            for (keyHex in keys) {
                queueDao.deleteFragments(keyHex)
                queueDao.deleteEntry(keyHex)
            }
        }
    }

    override suspend fun recoverAfterRestart(nowWallMs: Long): List<Bytes> =
        db.withTransaction {
            val expired = queueDao.findExpiredEntries(nowWallMs)
            for (e in expired) {
                queueDao.deleteFragments(e.entryKeyHex)
                queueDao.deleteEntry(e.entryKeyHex)
            }
            queueDao.resetAllRetryTimers(nowWallMs)
            expired.map { Bytes.fromHex(it.msgIdHex) }
        }

    override fun observePendingOwnCount(): Flow<Int> = queueDao.observePendingOwnCount()
}

public class RoomSeenCache(
    private val db: OmniMeshDatabase,
    private val maxEntries: Int = ProtocolConstants.SEEN_CACHE_MAX_ENTRIES,
) : SeenCache {
    private val dao = db.seenCacheDao()

    override suspend fun checkAndRecord(
        msgId: Bytes,
        fragIndex: Int,
        contentDigest16B: Bytes,
        nowWallMs: Long,
        expiresAtWallMs: Long,
    ): SeenLookupResult =
        db.withTransaction {
            dao.deleteExpired(nowWallMs)
            val idHex = msgId.toHexLower()
            val digestHex = contentDigest16B.toHexLower()
            val existing = dao.get(idHex, fragIndex)
            if (existing != null) {
                return@withTransaction if (existing.digestHex == digestHex) {
                    SeenLookupResult.Duplicate
                } else {
                    SeenLookupResult.Conflict
                }
            }
            val currentSize = dao.count()
            if (currentSize >= maxEntries) {
                dao.deleteOldest(currentSize - maxEntries + 1)
            }
            dao.upsert(SeenCacheEntity(idHex, fragIndex, digestHex, expiresAtWallMs))
            SeenLookupResult.New
        }

    override suspend fun pruneExpired(nowWallMs: Long): Int = dao.deleteExpired(nowWallMs)

    override suspend fun size(): Int = dao.count()
}

public class RoomContactStore(
    private val db: OmniMeshDatabase,
) : ContactStore {
    private val dao = db.contactDao()
    private val messageDao = db.messageDao()

    override fun observeContacts(): Flow<List<StoredContact>> =
        dao.observeContacts().map { list -> list.map { it.toModel() } }

    override fun observeRequests(): Flow<List<StoredContact>> =
        dao.observeRequests().map { list -> list.map { it.toModel() } }

    override suspend fun getByEd25519Pk(ed25519Pk: Bytes): StoredContact? =
        dao.getByEd25519(ed25519Pk.toHexLower())?.toModel()

    override suspend fun getByKeyId(keyId: Bytes): StoredContact? = dao.getByKeyId(keyId.toHexLower())?.toModel()

    override suspend fun upsertContact(contact: StoredContact) {
        dao.upsert(contact.toEntity())
    }

    override suspend fun markVerified(
        ed25519Pk: Bytes,
        verifiedAtMs: Long,
    ) {
        db.withTransaction {
            val existing = dao.getByEd25519(ed25519Pk.toHexLower()) ?: return@withTransaction
            dao.upsert(existing.copy(trustState = ContactTrustState.VERIFIED.name, verifiedAtMs = verifiedAtMs))
        }
    }

    override suspend fun markKeyChanged(
        ed25519Pk: Bytes,
        newX25519Pk: Bytes,
        newKeyId: Bytes,
    ) {
        db.withTransaction {
            val existing = dao.getByEd25519(ed25519Pk.toHexLower()) ?: return@withTransaction
            dao.upsert(
                existing.copy(
                    x25519Hex = newX25519Pk.toHexLower(),
                    previousKeyIdHex = existing.keyIdHex,
                    keyIdHex = newKeyId.toHexLower(),
                    trustState = ContactTrustState.KEY_CHANGED.name,
                    verifiedAtMs = null,
                ),
            )
        }
    }

    override suspend fun acceptRequest(
        ed25519Pk: Bytes,
        displayName: String,
    ) {
        db.withTransaction {
            val hex = ed25519Pk.toHexLower()
            val existing = dao.getByEd25519(hex) ?: return@withTransaction
            dao.upsert(existing.copy(displayName = displayName, trustState = ContactTrustState.UNVERIFIED.name))
            messageDao.clearRequestsForPeer(hex)
        }
    }

    override suspend fun setBlocked(
        ed25519Pk: Bytes,
        blocked: Boolean,
    ) {
        db.withTransaction {
            val existing = dao.getByEd25519(ed25519Pk.toHexLower()) ?: return@withTransaction
            val next = if (blocked) ContactTrustState.BLOCKED else ContactTrustState.UNVERIFIED
            dao.upsert(existing.copy(trustState = next.name))
        }
    }
}

public class RoomSettingsStore(
    private val db: OmniMeshDatabase,
) : SettingsStore {
    private val dao = db.settingsDao()

    override fun observeSettings(): Flow<AppSettings> = dao.observe().map { it?.toModel() ?: AppSettings() }

    override suspend fun getSettings(): AppSettings = dao.get()?.toModel() ?: AppSettings()

    override suspend fun updateInternetMode(
        mode: InternetMode,
        autoOffAtEpochMillis: Long?,
    ) {
        db.withTransaction {
            val current = dao.get()?.toModel() ?: AppSettings()
            val updated =
                current.copy(
                    internetMode = mode,
                    autoOffAtEpochMillis = if (mode == InternetMode.OFF) null else autoOffAtEpochMillis,
                )
            dao.upsert(updated.toEntity())
        }
    }

    override suspend fun markInternetDisclosureAccepted() {
        db.withTransaction {
            val current = dao.get()?.toModel() ?: AppSettings()
            dao.upsert(current.copy(internetDisclosureAccepted = true).toEntity())
        }
    }

    override suspend fun markBridgeOptInAccepted() {
        db.withTransaction {
            val current = dao.get()?.toModel() ?: AppSettings()
            dao.upsert(current.copy(bridgeOptInAccepted = true).toEntity())
        }
    }

    override suspend fun updateNostrRelays(relayUrls: List<String>) {
        db.withTransaction {
            val current = dao.get()?.toModel() ?: AppSettings()
            dao.upsert(current.copy(nostrRelayUrls = relayUrls.toList()).toEntity())
        }
    }

    override suspend fun updateDisplayName(displayName: String) {
        db.withTransaction {
            val current = dao.get()?.toModel() ?: AppSettings()
            dao.upsert(current.copy(localDisplayName = displayName).toEntity())
        }
    }
}

private fun encodeTransportsCsv(transports: Set<TransportKind>): String = transports.joinToString(",") { it.name }

private fun parseTransportsCsv(csv: String): Set<TransportKind> =
    if (csv.isBlank()) {
        emptySet()
    } else {
        csv.split(",").mapNotNull { runCatching { TransportKind.valueOf(it) }.getOrNull() }.toSet()
    }

private fun StoredMessage.toEntity(): MessageEntity =
    MessageEntity(
        msgIdHex = msgId.toHexLower(),
        peerEd25519Hex = conversationPeerEd25519Pk.toHexLower(),
        direction = direction.name,
        text = text,
        replyToMsgIdHex = replyToMsgIdHex,
        createdAtMs = timestamps.createdAtMs,
        expiresAtMs = timestamps.expiresAtMs,
        savedAtMs = timestamps.savedAtMs,
        deliveryStatus = deliveryStatus.name,
        transportsUsedCsv = encodeTransportsCsv(transportsUsed),
        isRequest = isRequest,
        isRead = isRead,
    )

private fun MessageEntity.toModel(): StoredMessage =
    StoredMessage(
        msgId = Bytes.fromHex(msgIdHex),
        conversationPeerEd25519Pk = Bytes.fromHex(peerEd25519Hex),
        direction = MessageDirection.valueOf(direction),
        text = text,
        replyToMsgIdHex = replyToMsgIdHex,
        timestamps = MessageTimestamps(createdAtMs, expiresAtMs, savedAtMs),
        deliveryStatus = StoredDeliveryStatus.valueOf(deliveryStatus),
        transportsUsed = parseTransportsCsv(transportsUsedCsv),
        isRequest = isRequest,
        isRead = isRead,
    )

private fun PartialAssemblyMeta.toEntity(): PartialAssemblyEntity =
    PartialAssemblyEntity(
        msgIdHex = msgId.toHexLower(),
        version = header.version,
        msgType = header.msgType,
        immutableFlags = header.immutableFlags,
        fragTotal = header.fragTotal,
        totalEncryptedLen = header.totalEncryptedLen,
        relayExpirySec = header.relayExpirySec,
        sourceNeighborKey = sourceNeighborKey,
        firstSeenWallMs = firstSeenWallMs,
        timeoutAtWallMs = timeoutAtWallMs,
        receivedBitmap = receivedBitmap,
    )

private fun PartialAssemblyEntity.toModel(): PartialAssemblyMeta =
    PartialAssemblyMeta(
        msgId = Bytes.fromHex(msgIdHex),
        header = PartialFrameHeader(version, msgType, immutableFlags, fragTotal, totalEncryptedLen, relayExpirySec),
        sourceNeighborKey = sourceNeighborKey,
        firstSeenWallMs = firstSeenWallMs,
        timeoutAtWallMs = timeoutAtWallMs,
        receivedBitmap = receivedBitmap,
    )

private fun QueueEntry.toEntity(entryKeyHex: String): QueueEntryEntity =
    QueueEntryEntity(
        entryKeyHex = entryKeyHex,
        msgIdHex = msgId.toHexLower(),
        msgType = msgType,
        recipientX25519Hex = recipientX25519Pk?.toHexLower(),
        isRelayedThirdParty = isRelayedThirdParty,
        sourcePeerHint = sourcePeerHint,
        createdAtMs = createdAtMs,
        expiresAtMs = expiresAtMs,
        relayExpirySec = relayExpirySec,
        attemptCount = retryState.attemptCount,
        nextRetryAtMs = retryState.nextRetryAtMs,
        status = retryState.status.name,
    )

private fun QueueEntryEntity.toModel(): QueueEntry =
    QueueEntry(
        msgId = Bytes.fromHex(entryKeyHex),
        msgType = msgType,
        recipientX25519Pk = recipientX25519Hex?.let { Bytes.fromHex(it) },
        isRelayedThirdParty = isRelayedThirdParty,
        sourcePeerHint = sourcePeerHint,
        createdAtMs = createdAtMs,
        expiresAtMs = expiresAtMs,
        relayExpirySec = relayExpirySec,
        retryState = QueueRetryState(attemptCount, nextRetryAtMs, StoredDeliveryStatus.valueOf(status)),
    )

private fun StoredWireFragment.toEntity(entryKeyHex: String): QueueFragmentEntity =
    QueueFragmentEntity(
        entryKeyHex = entryKeyHex,
        msgIdHex = msgId.toHexLower(),
        fragIndex = fragIndex,
        fragTotal = fragTotal,
        frameHex = frameBytes.toHexLower(),
    )

private fun QueueFragmentEntity.toModel(): StoredWireFragment =
    StoredWireFragment(
        msgId = Bytes.fromHex(msgIdHex),
        fragIndex = fragIndex,
        fragTotal = fragTotal,
        frameBytes = Bytes.fromHex(frameHex),
    )

private fun StoredContact.toEntity(): ContactEntity =
    ContactEntity(
        ed25519Hex = ed25519Pk.toHexLower(),
        x25519Hex = x25519Pk.toHexLower(),
        keyIdHex = keyId.toHexLower(),
        displayName = displayName,
        trustState = trustState.name,
        fingerprint = fingerprint,
        addedAtMs = addedAtMs,
        verifiedAtMs = verifiedAtMs,
        previousKeyIdHex = previousKeyId?.toHexLower(),
    )

private fun ContactEntity.toModel(): StoredContact =
    StoredContact(
        ed25519Pk = Bytes.fromHex(ed25519Hex),
        x25519Pk = Bytes.fromHex(x25519Hex),
        keyId = Bytes.fromHex(keyIdHex),
        displayName = displayName,
        trustState = ContactTrustState.valueOf(trustState),
        fingerprint = fingerprint,
        addedAtMs = addedAtMs,
        verifiedAtMs = verifiedAtMs,
        previousKeyId = previousKeyIdHex?.let { Bytes.fromHex(it) },
    )

private fun AppSettings.toEntity(): AppSettingsEntity =
    AppSettingsEntity(
        id = 1,
        internetMode = internetMode.name,
        internetDisclosureAccepted = internetDisclosureAccepted,
        bridgeOptInAccepted = bridgeOptInAccepted,
        autoOffAtMs = autoOffAtEpochMillis,
        nostrRelaysNewline = nostrRelayUrls.joinToString("\n"),
        localDisplayName = localDisplayName,
    )

private fun AppSettingsEntity.toModel(): AppSettings =
    AppSettings(
        internetMode = InternetMode.valueOf(internetMode),
        internetDisclosureAccepted = internetDisclosureAccepted,
        bridgeOptInAccepted = bridgeOptInAccepted,
        autoOffAtEpochMillis = autoOffAtMs,
        nostrRelayUrls = nostrRelaysNewline.lines().filter { it.isNotBlank() },
        localDisplayName = localDisplayName,
    )
