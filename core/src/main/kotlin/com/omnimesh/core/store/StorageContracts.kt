package com.omnimesh.core.store

import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.TransportKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Pure-Kotlin persistence contracts implemented in-memory (`A1.1`/`A1.2`) and via
 * Room + SQLCipher in `app-android/` (`A1.3`).
 *
 * Draft contracts (Phase 0 `A0.2`, aligned during `AB0.1`) — pending joint `AB0.2` freeze.
 * Full durability, save-before-send, restart, and panic-wipe guarantees are specified in
 * `docs/storage-and-keystore-contract.md`.
 */
public interface MessageStore {
    public fun observeConversation(peerEd25519Pk: Bytes): Flow<List<StoredMessage>>

    public fun observeConversationsSummary(): Flow<List<StoredMessage>>

    public fun observeMessageRequests(): Flow<List<StoredMessage>>

    public suspend fun getMessage(msgId: Bytes): StoredMessage?

    public suspend fun hasDeliveredMarker(msgId: Bytes): Boolean

    public suspend fun commitVerifiedInboundMessage(message: StoredMessage): Boolean

    public suspend fun commitVerifiedReceipt(
        receiptMsgId: Bytes,
        receiptExpiresAtMs: Long,
        ackedMsgId: Bytes,
        receiptSenderEd25519Pk: Bytes,
        deliveredAtMs: Long,
        viaTransport: TransportKind,
    ): Boolean

    public suspend fun recordOutboundTransportSend(
        msgId: Bytes,
        transport: TransportKind,
        status: StoredDeliveryStatus,
    )

    public suspend fun markExpired(msgId: Bytes)

    public suspend fun countActivePartialsForNeighbor(sourceNeighborKey: String): Int

    public suspend fun countTotalActivePartials(): Int

    public suspend fun getPartialMeta(msgId: Bytes): PartialAssemblyMeta?

    public suspend fun upsertPartialFragment(
        meta: PartialAssemblyMeta,
        fragIndex: Int,
        fragPayload: Bytes,
    ): PartialAssemblyMeta?

    public suspend fun getAllPartialFragments(msgId: Bytes): List<Bytes>

    public suspend fun deletePartial(msgId: Bytes)

    public suspend fun pruneExpiredPartials(nowWallMs: Long): Int

    public suspend fun pruneExpiredDeliveredMarkers(nowWallMs: Long): Int

    public suspend fun markConversationRead(peerEd25519Pk: Bytes) {}

    public suspend fun clearConversation(peerEd25519Pk: Bytes) {}

    public suspend fun clearAllMessages() {}

    public fun observeUnreadCounts(): Flow<Map<Bytes, Int>> = flowOf(emptyMap())

    public fun observePendingCountsByPeer(): Flow<Map<Bytes, Int>> = flowOf(emptyMap())
}

public interface QueueStore {
    public suspend fun enqueueOutboundAtomic(
        chatMessage: StoredMessage?,
        entry: QueueEntry,
        fragments: List<StoredWireFragment>,
    )

    public suspend fun enqueueRelayFrame(
        entry: QueueEntry,
        fragment: StoredWireFragment,
    ): Boolean

    public suspend fun listDueEntries(
        nowWallMs: Long,
        limit: Int = 64,
    ): List<QueueEntry>

    public suspend fun listPendingEntries(
        nowWallMs: Long,
        limit: Int = 64,
    ): List<QueueEntry> = listDueEntries(nowWallMs, limit)

    public suspend fun getFragments(msgId: Bytes): List<StoredWireFragment>

    public suspend fun recordRetryScheduled(
        msgId: Bytes,
        retryState: QueueRetryState,
    )

    public suspend fun triggerImmediateRetryForPending(nowWallMs: Long)

    public suspend fun completeAndRemove(msgId: Bytes)

    public suspend fun deleteOwnEntriesForRecipient(recipientX25519Pk: Bytes) {}

    public suspend fun deleteAllOwnEntries() {}

    public suspend fun recoverAfterRestart(nowWallMs: Long): List<Bytes>

    public fun observePendingOwnCount(): Flow<Int>
}

public interface SeenCache {
    public suspend fun checkAndRecord(
        msgId: Bytes,
        fragIndex: Int,
        contentDigest16B: Bytes,
        nowWallMs: Long,
        expiresAtWallMs: Long,
    ): SeenLookupResult

    public suspend fun pruneExpired(nowWallMs: Long): Int

    public suspend fun size(): Int
}

public interface ContactStore {
    public fun observeContacts(): Flow<List<StoredContact>>

    public fun observeRequests(): Flow<List<StoredContact>>

    public suspend fun getByEd25519Pk(ed25519Pk: Bytes): StoredContact?

    public suspend fun getByKeyId(keyId: Bytes): StoredContact?

    public suspend fun upsertContact(contact: StoredContact)

    public suspend fun markVerified(
        ed25519Pk: Bytes,
        verifiedAtMs: Long,
    )

    public suspend fun markKeyChanged(
        ed25519Pk: Bytes,
        newX25519Pk: Bytes,
        newKeyId: Bytes,
    )

    public suspend fun acceptRequest(
        ed25519Pk: Bytes,
        displayName: String,
    )

    public suspend fun setBlocked(
        ed25519Pk: Bytes,
        blocked: Boolean,
    )
}

public interface SettingsStore {
    public fun observeSettings(): Flow<AppSettings>

    public suspend fun getSettings(): AppSettings

    public suspend fun updateInternetMode(
        mode: InternetMode,
        autoOffAtEpochMillis: Long? = null,
    )

    public suspend fun markInternetDisclosureAccepted()

    public suspend fun markBridgeOptInAccepted()

    public suspend fun updateNostrRelays(relayUrls: List<String>)

    public suspend fun updateDisplayName(displayName: String) {}
}
