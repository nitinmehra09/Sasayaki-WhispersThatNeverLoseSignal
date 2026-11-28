package com.omnimesh.core.store

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.crypto.DecryptionKeyDescriptor
import com.omnimesh.core.crypto.KeyStore
import com.omnimesh.core.crypto.ProtocolCrypto
import com.omnimesh.core.crypto.PublicIdentity
import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.service.TransportKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thread-safe in-memory [MessageStore] enforcing atomic delivery markers, monotonic receipts,
 * and bounded partial reassembly buffers (`A1.1` / `A1.2`).
 */
public class InMemoryMessageStore : MessageStore {
    private val mutex = Mutex()
    private val messages = LinkedHashMap<Bytes, StoredMessage>()
    private val deliveredMarkers = LinkedHashMap<Bytes, Long>() // msgId -> expiresAtMs
    private val partialMetas = LinkedHashMap<Bytes, PartialAssemblyMeta>()
    private val partialFragments = LinkedHashMap<Bytes, MutableMap<Int, Bytes>>()
    private val messagesFlow = MutableStateFlow<List<StoredMessage>>(emptyList())

    internal suspend fun insertOutboundMessage(message: StoredMessage) {
        mutex.withLock {
            messages[message.msgId] = message
            emitLocked()
        }
    }

    internal suspend fun clearRequestsForPeer(peerEd25519Pk: Bytes) {
        mutex.withLock {
            var changed = false
            for ((k, v) in messages) {
                if (v.conversationPeerEd25519Pk == peerEd25519Pk && v.isRequest) {
                    messages[k] = v.copy(isRequest = false)
                    changed = true
                }
            }
            if (changed) emitLocked()
        }
    }

    public suspend fun clearAll() {
        mutex.withLock {
            messages.clear()
            deliveredMarkers.clear()
            partialMetas.clear()
            partialFragments.clear()
            emitLocked()
        }
    }

    override suspend fun clearConversation(peerEd25519Pk: Bytes) {
        mutex.withLock {
            val removed = messages.entries.removeIf { it.value.conversationPeerEd25519Pk == peerEd25519Pk }
            if (removed) emitLocked()
        }
    }

    override suspend fun clearAllMessages() {
        mutex.withLock {
            if (messages.isNotEmpty()) {
                messages.clear()
                emitLocked()
            }
        }
    }

    override fun observeConversation(peerEd25519Pk: Bytes): Flow<List<StoredMessage>> =
        messagesFlow.map { list ->
            list
                .filter { it.conversationPeerEd25519Pk == peerEd25519Pk && !it.isRequest }
                .sortedBy { it.timestamps.createdAtMs }
        }

    override fun observeConversationsSummary(): Flow<List<StoredMessage>> =
        messagesFlow.map { list ->
            list
                .filter { !it.isRequest }
                .groupBy { it.conversationPeerEd25519Pk }
                .values
                .map { thread -> thread.maxBy { it.timestamps.createdAtMs } }
                .sortedByDescending { it.timestamps.createdAtMs }
        }

    override fun observeMessageRequests(): Flow<List<StoredMessage>> =
        messagesFlow.map { list ->
            list.filter { it.isRequest }.sortedBy { it.timestamps.createdAtMs }
        }

    override suspend fun getMessage(msgId: Bytes): StoredMessage? = mutex.withLock { messages[msgId] }

    override suspend fun hasDeliveredMarker(msgId: Bytes): Boolean =
        mutex.withLock { deliveredMarkers.containsKey(msgId) }

    override suspend fun commitVerifiedInboundMessage(message: StoredMessage): Boolean =
        mutex.withLock {
            if (deliveredMarkers.containsKey(message.msgId)) {
                return@withLock false
            }
            messages[message.msgId] = message
            deliveredMarkers[message.msgId] = message.timestamps.expiresAtMs
            partialMetas.remove(message.msgId)
            partialFragments.remove(message.msgId)
            emitLocked()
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
        mutex.withLock {
            deliveredMarkers[receiptMsgId] = receiptExpiresAtMs
            partialMetas.remove(receiptMsgId)
            partialFragments.remove(receiptMsgId)

            val original = messages[ackedMsgId] ?: return@withLock false
            if (original.conversationPeerEd25519Pk != receiptSenderEd25519Pk) {
                return@withLock false
            }
            if (original.deliveryStatus == StoredDeliveryStatus.DELIVERED_CONFIRMED) {
                return@withLock false
            }
            messages[ackedMsgId] =
                original.copy(
                    deliveryStatus = StoredDeliveryStatus.DELIVERED_CONFIRMED,
                    transportsUsed = original.transportsUsed + viaTransport,
                    timestamps = original.timestamps.copy(savedAtMs = deliveredAtMs),
                )
            emitLocked()
            true
        }

    override suspend fun recordOutboundTransportSend(
        msgId: Bytes,
        transport: TransportKind,
        status: StoredDeliveryStatus,
    ) {
        mutex.withLock {
            val existing = messages[msgId] ?: return@withLock
            if (existing.deliveryStatus == StoredDeliveryStatus.DELIVERED_CONFIRMED) {
                return@withLock
            }
            val nextStatus =
                if (existing.deliveryStatus == StoredDeliveryStatus.SENT_UNCONFIRMED &&
                    status == StoredDeliveryStatus.SENT
                ) {
                    StoredDeliveryStatus.SENT_UNCONFIRMED
                } else {
                    status
                }
            messages[msgId] =
                existing.copy(
                    deliveryStatus = nextStatus,
                    transportsUsed = existing.transportsUsed + transport,
                )
            emitLocked()
        }
    }

    override suspend fun markExpired(msgId: Bytes) {
        mutex.withLock {
            val existing = messages[msgId] ?: return@withLock
            if (existing.deliveryStatus != StoredDeliveryStatus.DELIVERED_CONFIRMED) {
                messages[msgId] = existing.copy(deliveryStatus = StoredDeliveryStatus.EXPIRED)
                emitLocked()
            }
        }
    }

    override suspend fun countActivePartialsForNeighbor(sourceNeighborKey: String): Int =
        mutex.withLock { partialMetas.values.count { it.sourceNeighborKey == sourceNeighborKey } }

    override suspend fun countTotalActivePartials(): Int = mutex.withLock { partialMetas.size }

    override suspend fun getPartialMeta(msgId: Bytes): PartialAssemblyMeta? = mutex.withLock { partialMetas[msgId] }

    override suspend fun upsertPartialFragment(
        meta: PartialAssemblyMeta,
        fragIndex: Int,
        fragPayload: Bytes,
    ): PartialAssemblyMeta? =
        mutex.withLock {
            val existing = partialMetas[meta.msgId]
            if (existing != null && existing.header != meta.header) {
                return@withLock null
            }
            if (existing == null && partialMetas.size >= ProtocolConstants.MAX_TOTAL_INCOMPLETE) {
                val oldestKey = partialMetas.entries.minByOrNull { it.value.firstSeenWallMs }?.key
                if (oldestKey != null) {
                    partialMetas.remove(oldestKey)
                    partialFragments.remove(oldestKey)
                }
            }
            val frags = partialFragments.getOrPut(meta.msgId) { LinkedHashMap() }
            val existingFrag = frags[fragIndex]
            if (existingFrag != null && existingFrag != fragPayload) {
                return@withLock null
            }
            frags[fragIndex] = fragPayload
            val base = existing ?: meta
            val updated = base.copy(receivedBitmap = base.receivedBitmap or (1 shl fragIndex))
            partialMetas[meta.msgId] = updated
            updated
        }

    override suspend fun getAllPartialFragments(msgId: Bytes): List<Bytes> =
        mutex.withLock {
            val meta = partialMetas[msgId] ?: return@withLock emptyList()
            val frags = partialFragments[msgId] ?: return@withLock emptyList()
            (0 until meta.header.fragTotal).mapNotNull { frags[it] }
        }

    override suspend fun deletePartial(msgId: Bytes) {
        mutex.withLock {
            partialMetas.remove(msgId)
            partialFragments.remove(msgId)
        }
    }

    override suspend fun pruneExpiredPartials(nowWallMs: Long): Int =
        mutex.withLock {
            val toRemove =
                partialMetas.values
                    .filter { meta ->
                        nowWallMs > meta.timeoutAtWallMs ||
                            nowWallMs > meta.header.relayExpirySec * 1000L + ProtocolConstants.CLOCK_SKEW_GRACE_MS
                    }.map { it.msgId }
            toRemove.forEach {
                partialMetas.remove(it)
                partialFragments.remove(it)
            }
            toRemove.size
        }

    override suspend fun pruneExpiredDeliveredMarkers(nowWallMs: Long): Int =
        mutex.withLock {
            val expired =
                deliveredMarkers
                    .filterValues { exp -> nowWallMs > exp + ProtocolConstants.CLOCK_SKEW_GRACE_MS }
                    .keys
                    .toList()
            expired.forEach { deliveredMarkers.remove(it) }
            expired.size
        }

    override suspend fun markConversationRead(peerEd25519Pk: Bytes) {
        mutex.withLock {
            var changed = false
            for ((k, v) in messages) {
                if (v.conversationPeerEd25519Pk == peerEd25519Pk && !v.isRead) {
                    messages[k] = v.copy(isRead = true)
                    changed = true
                }
            }
            if (changed) emitLocked()
        }
    }

    override fun observeUnreadCounts(): Flow<Map<Bytes, Int>> =
        messagesFlow.map { list ->
            list
                .filter { !it.isRequest && it.direction == MessageDirection.INBOUND && !it.isRead }
                .groupingBy { it.conversationPeerEd25519Pk }
                .eachCount()
        }

    override fun observePendingCountsByPeer(): Flow<Map<Bytes, Int>> =
        messagesFlow.map { list ->
            list
                .filter { msg ->
                    !msg.isRequest &&
                        msg.direction == MessageDirection.OUTBOUND &&
                        msg.deliveryStatus in PENDING_STATUSES
                }.groupingBy { it.conversationPeerEd25519Pk }
                .eachCount()
        }

    private fun emitLocked() {
        messagesFlow.value = messages.values.toList()
    }

    private companion object {
        val PENDING_STATUSES =
            setOf(
                StoredDeliveryStatus.QUEUED,
                StoredDeliveryStatus.SENT,
                StoredDeliveryStatus.SENT_UNCONFIRMED,
            )
    }
}

/**
 * Thread-safe in-memory [QueueStore] enforcing atomic save-before-send and bounded relay queues.
 */
public class InMemoryQueueStore(
    private val messageStore: InMemoryMessageStore,
) : QueueStore {
    private val mutex = Mutex()
    private val entries = LinkedHashMap<Bytes, QueueEntry>()
    private val fragments = LinkedHashMap<Bytes, List<StoredWireFragment>>()
    private val pendingOwnCountFlow = MutableStateFlow(0)

    public suspend fun clearAll() {
        mutex.withLock {
            entries.clear()
            fragments.clear()
            pendingOwnCountFlow.value = 0
        }
    }

    override suspend fun enqueueOutboundAtomic(
        chatMessage: StoredMessage?,
        entry: QueueEntry,
        fragments: List<StoredWireFragment>,
    ) {
        mutex.withLock {
            if (chatMessage != null) {
                messageStore.insertOutboundMessage(chatMessage)
            }
            entries[entry.msgId] = entry
            this.fragments[entry.msgId] = fragments
            updatePendingCountLocked()
        }
    }

    override suspend fun enqueueRelayFrame(
        entry: QueueEntry,
        fragment: StoredWireFragment,
    ): Boolean =
        mutex.withLock {
            val relayEntries = entries.values.filter { it.isRelayedThirdParty }
            if (relayEntries.size >= ProtocolConstants.MAX_RELAY_QUEUE_FRAMES) {
                val oldest = relayEntries.minByOrNull { it.createdAtMs }
                if (oldest != null) {
                    entries.remove(oldest.msgId)
                    fragments.remove(oldest.msgId)
                }
            }
            val key = Bytes.copyOf(entry.msgId.toByteArray() + byteArrayOf(fragment.fragIndex.toByte()))
            entries[key] = entry.copy(msgId = key)
            fragments[key] = listOf(fragment)
            true
        }

    override suspend fun listDueEntries(
        nowWallMs: Long,
        limit: Int,
    ): List<QueueEntry> =
        mutex.withLock {
            entries.values
                .filter { e ->
                    e.retryState.nextRetryAtMs <= nowWallMs &&
                        e.expiresAtMs + ProtocolConstants.CLOCK_SKEW_GRACE_MS >= nowWallMs &&
                        (
                            e.retryState.status == StoredDeliveryStatus.QUEUED ||
                                e.retryState.status == StoredDeliveryStatus.SENT ||
                                e.retryState.status == StoredDeliveryStatus.SENT_UNCONFIRMED
                        )
                }.sortedBy { it.retryState.nextRetryAtMs }
                .take(limit)
        }

    override suspend fun listPendingEntries(
        nowWallMs: Long,
        limit: Int,
    ): List<QueueEntry> =
        mutex.withLock {
            entries.values
                .filter { e ->
                    e.expiresAtMs + ProtocolConstants.CLOCK_SKEW_GRACE_MS >= nowWallMs &&
                        (
                            e.retryState.status == StoredDeliveryStatus.QUEUED ||
                                e.retryState.status == StoredDeliveryStatus.SENT ||
                                e.retryState.status == StoredDeliveryStatus.SENT_UNCONFIRMED
                        )
                }.sortedBy { it.createdAtMs }
                .take(limit)
        }

    override suspend fun getFragments(msgId: Bytes): List<StoredWireFragment> =
        mutex.withLock { fragments[msgId].orEmpty() }

    override suspend fun recordRetryScheduled(
        msgId: Bytes,
        retryState: QueueRetryState,
    ) {
        mutex.withLock {
            val existing = entries[msgId] ?: return@withLock
            entries[msgId] = existing.copy(retryState = retryState)
            updatePendingCountLocked()
        }
    }

    override suspend fun triggerImmediateRetryForPending(nowWallMs: Long) {
        mutex.withLock {
            for ((k, v) in entries) {
                entries[k] = v.copy(retryState = v.retryState.copy(nextRetryAtMs = nowWallMs))
            }
        }
    }

    override suspend fun completeAndRemove(msgId: Bytes) {
        mutex.withLock {
            entries.remove(msgId)
            fragments.remove(msgId)
            updatePendingCountLocked()
        }
    }

    override suspend fun deleteOwnEntriesForRecipient(recipientX25519Pk: Bytes) {
        mutex.withLock {
            val keys =
                entries.entries
                    .filter { !it.value.isRelayedThirdParty && it.value.recipientX25519Pk == recipientX25519Pk }
                    .map { it.key }
            keys.forEach { key ->
                entries.remove(key)
                fragments.remove(key)
            }
            updatePendingCountLocked()
        }
    }

    override suspend fun deleteAllOwnEntries() {
        mutex.withLock {
            val keys = entries.entries.filter { !it.value.isRelayedThirdParty }.map { it.key }
            keys.forEach { key ->
                entries.remove(key)
                fragments.remove(key)
            }
            updatePendingCountLocked()
        }
    }

    override suspend fun recoverAfterRestart(nowWallMs: Long): List<Bytes> =
        mutex.withLock {
            val expiredIds = mutableListOf<Bytes>()
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val (key, entry) = iterator.next()
                if (entry.expiresAtMs < nowWallMs) {
                    expiredIds.add(entry.msgId)
                    iterator.remove()
                    fragments.remove(key)
                } else {
                    entries[key] = entry.copy(retryState = entry.retryState.copy(nextRetryAtMs = nowWallMs))
                }
            }
            updatePendingCountLocked()
            expiredIds
        }

    override fun observePendingOwnCount(): Flow<Int> = pendingOwnCountFlow

    private fun updatePendingCountLocked() {
        pendingOwnCountFlow.value =
            entries.values.count { !it.isRelayedThirdParty && it.msgType == ProtocolConstants.MSG_TYPE_DIRECT_MESSAGE }
    }
}

/**
 * Thread-safe bounded [SeenCache] with dual-bound expiry eviction and conflicting fragment detection.
 */
public class InMemorySeenCache(
    private val maxEntries: Int = ProtocolConstants.SEEN_CACHE_MAX_ENTRIES,
) : SeenCache {
    private data class CacheKey(
        val msgId: Bytes,
        val fragIndex: Int,
    )

    private data class CacheValue(
        val digest16B: Bytes,
        val expiresAtWallMs: Long,
        val insertedAtWallMs: Long,
    )

    private val mutex = Mutex()
    private val entries = LinkedHashMap<CacheKey, CacheValue>()

    public suspend fun clearAll() {
        mutex.withLock { entries.clear() }
    }

    override suspend fun checkAndRecord(
        msgId: Bytes,
        fragIndex: Int,
        contentDigest16B: Bytes,
        nowWallMs: Long,
        expiresAtWallMs: Long,
    ): SeenLookupResult =
        mutex.withLock {
            pruneLocked(nowWallMs)
            val key = CacheKey(msgId, fragIndex)
            val existing = entries[key]
            if (existing != null) {
                return@withLock if (existing.digest16B == contentDigest16B) {
                    SeenLookupResult.Duplicate
                } else {
                    SeenLookupResult.Conflict
                }
            }
            if (entries.size >= maxEntries) {
                val oldestKey = entries.entries.minByOrNull { it.value.expiresAtWallMs }?.key
                if (oldestKey != null) entries.remove(oldestKey)
            }
            entries[key] = CacheValue(contentDigest16B, expiresAtWallMs, nowWallMs)
            SeenLookupResult.New
        }

    override suspend fun pruneExpired(nowWallMs: Long): Int = mutex.withLock { pruneLocked(nowWallMs) }

    override suspend fun size(): Int = mutex.withLock { entries.size }

    private fun pruneLocked(nowWallMs: Long): Int {
        val expired = entries.filterValues { it.expiresAtWallMs < nowWallMs }.keys.toList()
        expired.forEach { entries.remove(it) }
        return expired.size
    }
}

public class InMemoryContactStore(
    private val messageStore: InMemoryMessageStore? = null,
) : ContactStore {
    private val mutex = Mutex()
    private val contacts = LinkedHashMap<Bytes, StoredContact>()
    private val allFlow = MutableStateFlow<List<StoredContact>>(emptyList())

    public suspend fun clearAll() {
        mutex.withLock {
            contacts.clear()
            allFlow.value = emptyList()
        }
    }

    override fun observeContacts(): Flow<List<StoredContact>> =
        allFlow.map { list -> list.filter { it.trustState != ContactTrustState.UNKNOWN_REQUEST } }

    override fun observeRequests(): Flow<List<StoredContact>> =
        allFlow.map { list -> list.filter { it.trustState == ContactTrustState.UNKNOWN_REQUEST } }

    override suspend fun getByEd25519Pk(ed25519Pk: Bytes): StoredContact? = mutex.withLock { contacts[ed25519Pk] }

    override suspend fun getByKeyId(keyId: Bytes): StoredContact? =
        mutex.withLock { contacts.values.firstOrNull { it.keyId == keyId } }

    override suspend fun upsertContact(contact: StoredContact) {
        mutex.withLock {
            contacts[contact.ed25519Pk] = contact
            emitLocked()
        }
    }

    override suspend fun markVerified(
        ed25519Pk: Bytes,
        verifiedAtMs: Long,
    ) {
        mutex.withLock {
            val existing = contacts[ed25519Pk] ?: return@withLock
            contacts[ed25519Pk] =
                existing.copy(
                    trustState = ContactTrustState.VERIFIED,
                    verifiedAtMs = verifiedAtMs,
                )
            emitLocked()
        }
    }

    override suspend fun markKeyChanged(
        ed25519Pk: Bytes,
        newX25519Pk: Bytes,
        newKeyId: Bytes,
    ) {
        mutex.withLock {
            val existing = contacts[ed25519Pk] ?: return@withLock
            contacts[ed25519Pk] =
                existing.copy(
                    x25519Pk = newX25519Pk,
                    previousKeyId = existing.keyId,
                    keyId = newKeyId,
                    trustState = ContactTrustState.KEY_CHANGED,
                    verifiedAtMs = null,
                )
            emitLocked()
        }
    }

    override suspend fun acceptRequest(
        ed25519Pk: Bytes,
        displayName: String,
    ) {
        mutex.withLock {
            val existing = contacts[ed25519Pk] ?: return@withLock
            contacts[ed25519Pk] =
                existing.copy(
                    displayName = displayName,
                    trustState = ContactTrustState.UNVERIFIED,
                )
            emitLocked()
        }
        messageStore?.clearRequestsForPeer(ed25519Pk)
    }

    override suspend fun setBlocked(
        ed25519Pk: Bytes,
        blocked: Boolean,
    ) {
        mutex.withLock {
            val existing = contacts[ed25519Pk] ?: return@withLock
            val nextState =
                if (blocked) {
                    ContactTrustState.BLOCKED
                } else {
                    ContactTrustState.UNVERIFIED
                }
            contacts[ed25519Pk] = existing.copy(trustState = nextState)
            emitLocked()
        }
    }

    private fun emitLocked() {
        allFlow.value = contacts.values.toList()
    }
}

public class InMemorySettingsStore(
    initial: AppSettings = AppSettings(),
) : SettingsStore {
    private val mutex = Mutex()
    private val flow = MutableStateFlow(initial)

    public suspend fun clearAll() {
        mutex.withLock { flow.value = AppSettings() }
    }

    override fun observeSettings(): Flow<AppSettings> = flow

    override suspend fun getSettings(): AppSettings = mutex.withLock { flow.value }

    override suspend fun updateInternetMode(
        mode: InternetMode,
        autoOffAtEpochMillis: Long?,
    ) {
        mutex.withLock {
            flow.value =
                flow.value.copy(
                    internetMode = mode,
                    autoOffAtEpochMillis = if (mode == InternetMode.OFF) null else autoOffAtEpochMillis,
                )
        }
    }

    override suspend fun markInternetDisclosureAccepted() {
        mutex.withLock { flow.value = flow.value.copy(internetDisclosureAccepted = true) }
    }

    override suspend fun markBridgeOptInAccepted() {
        mutex.withLock { flow.value = flow.value.copy(bridgeOptInAccepted = true) }
    }

    override suspend fun updateNostrRelays(relayUrls: List<String>) {
        mutex.withLock { flow.value = flow.value.copy(nostrRelayUrls = relayUrls.toList()) }
    }

    override suspend fun updateDisplayName(displayName: String) {
        mutex.withLock { flow.value = flow.value.copy(localDisplayName = displayName) }
    }
}

/**
 * In-memory [KeyStore] for JVM unit tests, golden-vector verification, and simulator runs (`A1.1`/`A1.2`).
 * Supports Phase 8 key rotation (retaining retired decryption keys during grace period).
 */
public class InMemoryKeyStore(
    private val crypto: CryptoBackend,
    private val initialEd25519Seed: ByteArray? = null,
    private val initialX25519Sk: ByteArray? = null,
) : KeyStore {
    private class StoredSecretIdentity(
        val publicIdentity: PublicIdentity,
        val ed25519Seed: ByteArray,
        val x25519Sk: ByteArray,
    )

    private val mutex = Mutex()
    private var primary: StoredSecretIdentity? = null
    private val retiredX25519 = LinkedHashMap<Bytes, Pair<Bytes, ByteArray>>() // keyId -> (x25519Pk, x25519Sk)
    private var dbKey: ByteArray? = null

    init {
        if (initialEd25519Seed != null && initialX25519Sk != null) {
            createIdentityLocked(initialEd25519Seed, initialX25519Sk)
        }
    }

    override suspend fun getOrCreateIdentity(): PublicIdentity =
        mutex.withLock {
            primary?.publicIdentity ?: createIdentityLocked(null, null).publicIdentity
        }

    override suspend fun hasIdentity(): Boolean = mutex.withLock { primary != null }

    override suspend fun listDecryptionKeys(): List<DecryptionKeyDescriptor> =
        mutex.withLock {
            val out = mutableListOf<DecryptionKeyDescriptor>()
            primary?.let {
                out.add(
                    DecryptionKeyDescriptor(
                        keyId = it.publicIdentity.keyId,
                        x25519PublicKey = it.publicIdentity.x25519PublicKey,
                        isPrimary = true,
                    ),
                )
            }
            for ((kid, pair) in retiredX25519) {
                out.add(DecryptionKeyDescriptor(keyId = kid, x25519PublicKey = pair.first, isPrimary = false))
            }
            out
        }

    override suspend fun signCanonicalBytes(canonicalBytes: Bytes): Bytes =
        mutex.withLock {
            val active = primary ?: createIdentityLocked(null, null)
            Bytes.copyOf(crypto.ed25519SignDetached(canonicalBytes.toByteArray(), active.ed25519Seed))
        }

    override suspend fun computeX25519SharedSecret(
        keyId: Bytes,
        ephemeralPublicKey: Bytes,
    ): ByteArray? =
        mutex.withLock {
            val sk =
                when {
                    primary?.publicIdentity?.keyId == keyId -> primary?.x25519Sk
                    retiredX25519.containsKey(keyId) -> retiredX25519[keyId]?.second
                    else -> null
                } ?: return@withLock null
            crypto.x25519ScalarMult(sk, ephemeralPublicKey.toByteArray())
        }

    override suspend fun getOrCreateDatabaseKey(): ByteArray =
        mutex.withLock {
            val key = dbKey ?: crypto.randomBytes(32).also { dbKey = it }
            key.copyOf()
        }

    /**
     * Phase 8 local identity rotation: replaces active keypair while retaining previous X25519 key
     * for decrypting in-flight delayed messages. Returns `(oldIdentity, newIdentity, oldEd25519SeedCopy)`.
     */
    public suspend fun rotateIdentity(): Pair<PublicIdentity, PublicIdentity> =
        mutex.withLock {
            val old = primary ?: createIdentityLocked(initialEd25519Seed, initialX25519Sk)
            retiredX25519[old.publicIdentity.keyId] = old.publicIdentity.x25519PublicKey to old.x25519Sk.copyOf()
            crypto.zeroize(old.ed25519Seed)
            crypto.zeroize(old.x25519Sk)
            val fresh = createIdentityLocked(null, null)
            old.publicIdentity to fresh.publicIdentity
        }

    override suspend fun destroyAllKeys() {
        mutex.withLock {
            primary?.let {
                crypto.zeroize(it.ed25519Seed)
                crypto.zeroize(it.x25519Sk)
            }
            primary = null
            for ((_, pair) in retiredX25519) {
                crypto.zeroize(pair.second)
            }
            retiredX25519.clear()
            dbKey?.let { crypto.zeroize(it) }
            dbKey = null
        }
    }

    private fun createIdentityLocked(
        edSeedOverride: ByteArray?,
        xSkOverride: ByteArray?,
    ): StoredSecretIdentity {
        val edSeed = edSeedOverride?.copyOf() ?: crypto.ed25519GenerateKeyPair().privateKey
        val edPk = crypto.ed25519PublicFromSeed(edSeed)
        val xSk = xSkOverride?.copyOf() ?: crypto.x25519GenerateKeyPair().privateKey
        val xPk = crypto.x25519PublicFromPrivate(xSk)
        val keyId = ProtocolCrypto.deriveKeyId(crypto, edPk, xPk)
        val id =
            StoredSecretIdentity(
                publicIdentity =
                    PublicIdentity(
                        ed25519PublicKey = Bytes.copyOf(edPk),
                        x25519PublicKey = Bytes.copyOf(xPk),
                        keyId = keyId,
                    ),
                ed25519Seed = edSeed,
                x25519Sk = xSk,
            )
        primary = id
        return id
    }
}
