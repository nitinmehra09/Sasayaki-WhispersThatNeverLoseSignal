package com.omnimesh.app.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.omnimesh.core.crypto.KeyStore
import kotlinx.coroutines.flow.Flow
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

@Dao
public interface MessageDao {
    @Query("SELECT * FROM messages WHERE peer_ed25519_hex = :peerHex AND is_request = 0 ORDER BY created_at_ms ASC")
    public fun observeConversation(peerHex: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE is_request = 0 ORDER BY created_at_ms DESC")
    public fun observeAllNonRequests(): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE is_request = 1 ORDER BY created_at_ms ASC")
    public fun observeRequests(): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE msg_id_hex = :msgIdHex")
    public suspend fun getById(msgIdHex: String): MessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsert(entity: MessageEntity)

    @Query("UPDATE messages SET is_request = 0 WHERE peer_ed25519_hex = :peerHex")
    public suspend fun clearRequestsForPeer(peerHex: String)

    @Query("UPDATE messages SET is_read = 1 WHERE peer_ed25519_hex = :peerHex AND is_read = 0")
    public suspend fun markConversationRead(peerHex: String)

    @Query("DELETE FROM messages WHERE peer_ed25519_hex = :peerHex")
    public suspend fun deleteConversationMessages(peerHex: String)

    @Query("DELETE FROM messages")
    public suspend fun deleteAllMessages()

    @Query("SELECT COUNT(*) FROM delivered_markers WHERE msg_id_hex = :msgIdHex")
    public suspend fun countDeliveredMarker(msgIdHex: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsertDeliveredMarker(marker: DeliveredMarkerEntity)

    @Query("DELETE FROM delivered_markers WHERE expires_at_ms < :cutoffMs")
    public suspend fun deleteExpiredDeliveredMarkers(cutoffMs: Long): Int

    @Query("SELECT COUNT(*) FROM partial_assemblies WHERE source_neighbor_key = :neighborKey")
    public suspend fun countPartialsForNeighbor(neighborKey: String): Int

    @Query("SELECT COUNT(*) FROM partial_assemblies")
    public suspend fun countAllPartials(): Int

    @Query("SELECT * FROM partial_assemblies WHERE msg_id_hex = :msgIdHex")
    public suspend fun getPartialMeta(msgIdHex: String): PartialAssemblyEntity?

    @Query("SELECT msg_id_hex FROM partial_assemblies ORDER BY first_seen_wall_ms ASC LIMIT 1")
    public suspend fun findOldestPartialMsgId(): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsertPartialMeta(meta: PartialAssemblyEntity)

    @Query("SELECT * FROM partial_fragments WHERE msg_id_hex = :msgIdHex AND frag_index = :fragIndex")
    public suspend fun getPartialFragment(
        msgIdHex: String,
        fragIndex: Int,
    ): PartialFragmentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsertPartialFragment(frag: PartialFragmentEntity)

    @Query("SELECT * FROM partial_fragments WHERE msg_id_hex = :msgIdHex ORDER BY frag_index ASC")
    public suspend fun getAllPartialFragments(msgIdHex: String): List<PartialFragmentEntity>

    @Query("DELETE FROM partial_assemblies WHERE msg_id_hex = :msgIdHex")
    public suspend fun deletePartialMeta(msgIdHex: String)

    @Query("DELETE FROM partial_fragments WHERE msg_id_hex = :msgIdHex")
    public suspend fun deletePartialFragments(msgIdHex: String)

    @Query(
        "SELECT msg_id_hex FROM partial_assemblies " +
            "WHERE timeout_at_wall_ms < :nowWallMs OR (relay_expiry_sec * 1000 + 300000) < :nowWallMs",
    )
    public suspend fun findExpiredPartialIds(nowWallMs: Long): List<String>
}

@Dao
public interface QueueDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsertEntry(entry: QueueEntryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsertFragments(fragments: List<QueueFragmentEntity>)

    @Query("SELECT COUNT(*) FROM outbound_queue WHERE is_relayed_third_party = 1")
    public suspend fun countRelayedEntries(): Int

    @Query(
        "SELECT entry_key_hex FROM outbound_queue " +
            "WHERE is_relayed_third_party = 1 ORDER BY created_at_ms ASC LIMIT 1",
    )
    public suspend fun findOldestRelayKey(): String?

    @Query(
        "SELECT * FROM outbound_queue WHERE next_retry_at_ms <= :nowWallMs " +
            "AND (expires_at_ms + 300000) >= :nowWallMs " +
            "AND status IN ('QUEUED', 'SENT', 'SENT_UNCONFIRMED') ORDER BY next_retry_at_ms ASC LIMIT :limit",
    )
    public suspend fun listDueEntries(
        nowWallMs: Long,
        limit: Int,
    ): List<QueueEntryEntity>

    @Query(
        "SELECT * FROM outbound_queue WHERE (expires_at_ms + 300000) >= :nowWallMs " +
            "AND status IN ('QUEUED', 'SENT', 'SENT_UNCONFIRMED') ORDER BY created_at_ms ASC LIMIT :limit",
    )
    public suspend fun listPendingEntries(
        nowWallMs: Long,
        limit: Int,
    ): List<QueueEntryEntity>

    @Query("SELECT * FROM queue_fragments WHERE entry_key_hex = :entryKeyHex ORDER BY frag_index ASC")
    public suspend fun getFragments(entryKeyHex: String): List<QueueFragmentEntity>

    @Query(
        "UPDATE outbound_queue SET attempt_count = :attempts, " +
            "next_retry_at_ms = :nextRetryAtMs, status = :status WHERE entry_key_hex = :entryKeyHex",
    )
    public suspend fun updateRetry(
        entryKeyHex: String,
        attempts: Int,
        nextRetryAtMs: Long,
        status: String,
    )

    @Query("UPDATE outbound_queue SET next_retry_at_ms = :nowWallMs")
    public suspend fun resetAllRetryTimers(nowWallMs: Long)

    @Query("DELETE FROM outbound_queue WHERE entry_key_hex = :entryKeyHex")
    public suspend fun deleteEntry(entryKeyHex: String)

    @Query("DELETE FROM queue_fragments WHERE entry_key_hex = :entryKeyHex")
    public suspend fun deleteFragments(entryKeyHex: String)

    @Query(
        "SELECT entry_key_hex FROM outbound_queue " +
            "WHERE is_relayed_third_party = 0 AND recipient_x25519_hex = :recipientX25519Hex",
    )
    public suspend fun findOwnKeysForRecipient(recipientX25519Hex: String): List<String>

    @Query("SELECT entry_key_hex FROM outbound_queue WHERE is_relayed_third_party = 0")
    public suspend fun findAllOwnKeys(): List<String>

    @Query("SELECT * FROM outbound_queue WHERE expires_at_ms < :nowWallMs")
    public suspend fun findExpiredEntries(nowWallMs: Long): List<QueueEntryEntity>

    @Query("SELECT COUNT(*) FROM outbound_queue WHERE is_relayed_third_party = 0 AND msg_type = 1")
    public fun observePendingOwnCount(): Flow<Int>
}

@Dao
public interface SeenCacheDao {
    @Query("SELECT * FROM seen_cache WHERE msg_id_hex = :msgIdHex AND frag_index = :fragIndex")
    public suspend fun get(
        msgIdHex: String,
        fragIndex: Int,
    ): SeenCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsert(entity: SeenCacheEntity)

    @Query("DELETE FROM seen_cache WHERE expires_at_wall_ms < :nowWallMs")
    public suspend fun deleteExpired(nowWallMs: Long): Int

    @Query("SELECT COUNT(*) FROM seen_cache")
    public suspend fun count(): Int

    @Query(
        "DELETE FROM seen_cache WHERE rowid IN " +
            "(SELECT rowid FROM seen_cache ORDER BY expires_at_wall_ms ASC LIMIT :excess)",
    )
    public suspend fun deleteOldest(excess: Int)
}

@Dao
public interface ContactDao {
    @Query("SELECT * FROM contacts WHERE trust_state != 'UNKNOWN_REQUEST' ORDER BY display_name ASC")
    public fun observeContacts(): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts WHERE trust_state = 'UNKNOWN_REQUEST' ORDER BY added_at_ms DESC")
    public fun observeRequests(): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts WHERE ed25519_hex = :ed25519Hex")
    public suspend fun getByEd25519(ed25519Hex: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE key_id_hex = :keyIdHex LIMIT 1")
    public suspend fun getByKeyId(keyIdHex: String): ContactEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsert(entity: ContactEntity)
}

@Dao
public interface SettingsDao {
    @Query("SELECT * FROM app_settings WHERE id = 1")
    public fun observe(): Flow<AppSettingsEntity?>

    @Query("SELECT * FROM app_settings WHERE id = 1")
    public suspend fun get(): AppSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public suspend fun upsert(entity: AppSettingsEntity)
}

@Database(
    entities = [
        MessageEntity::class,
        DeliveredMarkerEntity::class,
        PartialAssemblyEntity::class,
        PartialFragmentEntity::class,
        QueueEntryEntity::class,
        QueueFragmentEntity::class,
        SeenCacheEntity::class,
        ContactEntity::class,
        AppSettingsEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
public abstract class OmniMeshDatabase : RoomDatabase() {
    public abstract fun messageDao(): MessageDao

    public abstract fun queueDao(): QueueDao

    public abstract fun seenCacheDao(): SeenCacheDao

    public abstract fun contactDao(): ContactDao

    public abstract fun settingsDao(): SettingsDao

    public companion object {
        public const val DB_NAME: String = "omnimesh.db"

        /**
         * Opens the encrypted SQLCipher Room database using the 32-byte Keystore-wrapped DB key
         * and zeroizes the plaintext key buffer immediately after factory construction.
         */
        public suspend fun openEncrypted(
            context: Context,
            keyStore: KeyStore,
            dbFile: File = context.getDatabasePath(DB_NAME),
        ): OmniMeshDatabase {
            System.loadLibrary("sqlcipher")
            val rawKey = keyStore.getOrCreateDatabaseKey()
            return try {
                val factory = SupportOpenHelperFactory(rawKey)
                Room
                    .databaseBuilder(context, OmniMeshDatabase::class.java, dbFile.absolutePath)
                    .openHelperFactory(factory)
                    .build()
            } finally {
                rawKey.fill(0)
            }
        }
    }
}
