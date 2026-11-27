package com.omnimesh.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "messages")
public data class MessageEntity(
    @PrimaryKey @ColumnInfo(name = "msg_id_hex") val msgIdHex: String,
    @ColumnInfo(name = "peer_ed25519_hex") val peerEd25519Hex: String,
    @ColumnInfo(name = "direction") val direction: String,
    @ColumnInfo(name = "text") val text: String,
    @ColumnInfo(name = "reply_to_msg_id_hex") val replyToMsgIdHex: String?,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms") val expiresAtMs: Long,
    @ColumnInfo(name = "saved_at_ms") val savedAtMs: Long,
    @ColumnInfo(name = "delivery_status") val deliveryStatus: String,
    @ColumnInfo(name = "transports_used_csv") val transportsUsedCsv: String,
    @ColumnInfo(name = "is_request") val isRequest: Boolean,
    @ColumnInfo(name = "is_read", defaultValue = "1") val isRead: Boolean = true,
)

@Entity(tableName = "delivered_markers")
public data class DeliveredMarkerEntity(
    @PrimaryKey @ColumnInfo(name = "msg_id_hex") val msgIdHex: String,
    @ColumnInfo(name = "expires_at_ms") val expiresAtMs: Long,
)

@Entity(tableName = "partial_assemblies")
public data class PartialAssemblyEntity(
    @PrimaryKey @ColumnInfo(name = "msg_id_hex") val msgIdHex: String,
    @ColumnInfo(name = "version") val version: Int,
    @ColumnInfo(name = "msg_type") val msgType: Int,
    @ColumnInfo(name = "immutable_flags") val immutableFlags: Int,
    @ColumnInfo(name = "frag_total") val fragTotal: Int,
    @ColumnInfo(name = "total_encrypted_len") val totalEncryptedLen: Int,
    @ColumnInfo(name = "relay_expiry_sec") val relayExpirySec: Long,
    @ColumnInfo(name = "source_neighbor_key") val sourceNeighborKey: String,
    @ColumnInfo(name = "first_seen_wall_ms") val firstSeenWallMs: Long,
    @ColumnInfo(name = "timeout_at_wall_ms") val timeoutAtWallMs: Long,
    @ColumnInfo(name = "received_bitmap") val receivedBitmap: Int,
)

@Entity(tableName = "partial_fragments", primaryKeys = ["msg_id_hex", "frag_index"])
public data class PartialFragmentEntity(
    @ColumnInfo(name = "msg_id_hex") val msgIdHex: String,
    @ColumnInfo(name = "frag_index") val fragIndex: Int,
    @ColumnInfo(name = "payload_hex") val payloadHex: String,
)

@Entity(tableName = "outbound_queue")
public data class QueueEntryEntity(
    @PrimaryKey @ColumnInfo(name = "entry_key_hex") val entryKeyHex: String,
    @ColumnInfo(name = "msg_id_hex") val msgIdHex: String,
    @ColumnInfo(name = "msg_type") val msgType: Int,
    @ColumnInfo(name = "recipient_x25519_hex") val recipientX25519Hex: String?,
    @ColumnInfo(name = "is_relayed_third_party") val isRelayedThirdParty: Boolean,
    @ColumnInfo(name = "source_peer_hint") val sourcePeerHint: String?,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms") val expiresAtMs: Long,
    @ColumnInfo(name = "relay_expiry_sec") val relayExpirySec: Long,
    @ColumnInfo(name = "attempt_count") val attemptCount: Int,
    @ColumnInfo(name = "next_retry_at_ms") val nextRetryAtMs: Long,
    @ColumnInfo(name = "status") val status: String,
)

@Entity(tableName = "queue_fragments", primaryKeys = ["entry_key_hex", "frag_index"])
public data class QueueFragmentEntity(
    @ColumnInfo(name = "entry_key_hex") val entryKeyHex: String,
    @ColumnInfo(name = "msg_id_hex") val msgIdHex: String,
    @ColumnInfo(name = "frag_index") val fragIndex: Int,
    @ColumnInfo(name = "frag_total") val fragTotal: Int,
    @ColumnInfo(name = "frame_hex") val frameHex: String,
)

@Entity(tableName = "seen_cache", primaryKeys = ["msg_id_hex", "frag_index"])
public data class SeenCacheEntity(
    @ColumnInfo(name = "msg_id_hex") val msgIdHex: String,
    @ColumnInfo(name = "frag_index") val fragIndex: Int,
    @ColumnInfo(name = "digest_hex") val digestHex: String,
    @ColumnInfo(name = "expires_at_wall_ms") val expiresAtWallMs: Long,
)

@Entity(tableName = "contacts")
public data class ContactEntity(
    @PrimaryKey @ColumnInfo(name = "ed25519_hex") val ed25519Hex: String,
    @ColumnInfo(name = "x25519_hex") val x25519Hex: String,
    @ColumnInfo(name = "key_id_hex") val keyIdHex: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "trust_state") val trustState: String,
    @ColumnInfo(name = "fingerprint") val fingerprint: String,
    @ColumnInfo(name = "added_at_ms") val addedAtMs: Long,
    @ColumnInfo(name = "verified_at_ms") val verifiedAtMs: Long?,
    @ColumnInfo(name = "previous_key_id_hex") val previousKeyIdHex: String?,
)

@Entity(tableName = "app_settings")
public data class AppSettingsEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: Int = 1,
    @ColumnInfo(name = "internet_mode") val internetMode: String,
    @ColumnInfo(name = "internet_disclosure_accepted") val internetDisclosureAccepted: Boolean,
    @ColumnInfo(name = "bridge_opt_in_accepted") val bridgeOptInAccepted: Boolean,
    @ColumnInfo(name = "auto_off_at_ms") val autoOffAtMs: Long?,
    @ColumnInfo(name = "nostr_relays_newline") val nostrRelaysNewline: String,
    @ColumnInfo(name = "local_display_name") val localDisplayName: String? = null,
)
