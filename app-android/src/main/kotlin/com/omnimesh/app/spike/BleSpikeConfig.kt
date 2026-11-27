package com.omnimesh.app.spike

import android.Manifest
import android.os.Build
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Constants and API-level permission rules for the Phase 0 BLE Feasibility Spike (`B0.1`).
 * Intentionally decoupled from OmniMesh's protocol and `Transport` contracts until `AB0.2`.
 */
public object BleSpikeConfig {
    public val SPIKE_SERVICE_UUID: UUID = UUID.fromString("0000F0A0-0000-1000-8000-00805F9B34FB")
    public val SPIKE_TX_CHAR_UUID: UUID = UUID.fromString("0000F0A1-0000-1000-8000-00805F9B34FB")
    public val SPIKE_RX_CHAR_UUID: UUID = UUID.fromString("0000F0A2-0000-1000-8000-00805F9B34FB")
    public val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    public const val REQUESTED_MTU: Int = 517
    public const val DEFAULT_MTU: Int = 23
    public const val EPHEMERAL_ID_BYTES: Int = 8

    /**
     * Probe sizes aligned with `protocol-spec.md` §2 & §10:
     * - `64` B: minimal heartbeat sanity check
     * - `232` B: fallback wire frame (`32` B header + `200` B payload, fits 247 B ATT MTU)
     * - `480` B: canonical Phase 1 max wire frame (`32` B header + `448` B payload, fits 517 B ATT MTU)
     * - `512` B: GATT max single-attribute stress check
     */
    public val TEST_PAYLOAD_SIZES: List<Int> = listOf(64, 232, 480, 512)

    private val FRAME_MAGIC: ByteArray = byteArrayOf(0x4F, 0x4D, 0x53, 0x50) // "OMSP"
    private const val HEADER_SIZE_BYTES: Int = 8

    /**
     * Returns the runtime permissions required for BLE discovery, advertising, GATT exchange,
     * and foreground-service notifications at [apiLevel].
     */
    public fun requiredPermissionsForApi(apiLevel: Int): List<String> {
        val permissions = mutableListOf<String>()
        if (apiLevel >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_ADVERTISE
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (apiLevel >= Build.VERSION_CODES.TIRAMISU) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        return permissions
    }

    /**
     * Builds a deterministic raw test frame of [payloadSizeBytes] bytes carrying [sequence].
     */
    public fun buildTestFrame(
        sequence: Int,
        payloadSizeBytes: Int,
    ): ByteArray {
        require(payloadSizeBytes >= HEADER_SIZE_BYTES) {
            "payloadSizeBytes must be at least $HEADER_SIZE_BYTES bytes"
        }
        val buffer = ByteBuffer.allocate(payloadSizeBytes)
        buffer.put(FRAME_MAGIC)
        buffer.putInt(sequence)
        for (index in HEADER_SIZE_BYTES until payloadSizeBytes) {
            buffer.put(((sequence + index) and 0xFF).toByte())
        }
        return buffer.array()
    }

    /**
     * Extracts the sequence number from a valid spike test frame, or returns `null` if invalid.
     */
    public fun parseTestFrameSequence(frame: ByteArray): Int? {
        val isValid =
            frame.size >= HEADER_SIZE_BYTES &&
                FRAME_MAGIC.indices.all { index -> frame[index] == FRAME_MAGIC[index] }
        return if (isValid) {
            ByteBuffer.wrap(frame, FRAME_MAGIC.size, Int.SIZE_BYTES).int
        } else {
            null
        }
    }
}
