package com.omnimesh.transport.ble

import java.nio.ByteBuffer
import kotlin.math.min

/**
 * Transparent BLE GATT link-layer frame segmentation and reassembly codec (`B1.2`).
 *
 * Allows `:transports:ble-mesh` to transfer opaque OmniMesh wire frames up to [maxWireFrameBytes]
 * (e.g., `480` B) byte-for-byte intact even over Android phones whose negotiated ATT MTU is smaller
 * than `maxWireFrameBytes + 3` (down to the BLE 4.0 floor of `MTU = 23` / `20` B payload).
 *
 * Link chunk binary header (4 bytes, big-endian):
 * - Offset `0..1` (`uint16`): `linkFrameId` (per-link monotonically incremented chunk sequence ID)
 * - Offset `2` (`uint8`): `chunkIndex` (`0 until chunkTotal`)
 * - Offset `3` (`uint8`): `chunkTotal` (`1..MAX_LINK_CHUNKS`)
 * - Offset `4..end`: opaque slice of the OmniMesh wire frame (`>= 1` byte)
 */
public object BleLinkFrameCodec {
    public const val LINK_HEADER_BYTES: Int = 4
    public const val MIN_ATT_MTU: Int = 23
    public const val ATT_OVERHEAD_BYTES: Int = 3
    public const val MAX_GATT_ATTRIBUTE_BYTES: Int = 512
    public const val MAX_LINK_CHUNKS: Int = 64

    /**
     * Computes maximum usable bytes per BLE GATT write/notify for [negotiatedMtu].
     */
    public fun maxGattPayloadBytes(negotiatedMtu: Int): Int {
        val clampedMtu = negotiatedMtu.coerceAtLeast(MIN_ATT_MTU)
        return min(clampedMtu - ATT_OVERHEAD_BYTES, MAX_GATT_ATTRIBUTE_BYTES)
    }

    /**
     * Segments an opaque [wireFrame] into 1 or more BLE GATT chunks respecting [negotiatedMtu].
     */
    public fun segment(
        linkFrameId: Int,
        wireFrame: ByteArray,
        negotiatedMtu: Int,
    ): List<ByteArray> {
        require(wireFrame.isNotEmpty()) { "Wire frame must not be empty" }
        val maxChunkBytes = maxGattPayloadBytes(negotiatedMtu)
        val maxDataPerChunk = maxChunkBytes - LINK_HEADER_BYTES
        require(maxDataPerChunk >= 1) { "Negotiated MTU $negotiatedMtu too small for link header" }

        val chunkTotal = (wireFrame.size + maxDataPerChunk - 1) / maxDataPerChunk
        require(chunkTotal in 1..MAX_LINK_CHUNKS) {
            "Wire frame (${wireFrame.size}B) exceeds $MAX_LINK_CHUNKS link chunks at MTU $negotiatedMtu"
        }

        val chunks = ArrayList<ByteArray>(chunkTotal)
        var offset = 0
        for (chunkIndex in 0 until chunkTotal) {
            val sliceLen = min(maxDataPerChunk, wireFrame.size - offset)
            val chunk = ByteArray(LINK_HEADER_BYTES + sliceLen)
            chunk[0] = ((linkFrameId ushr 8) and 0xFF).toByte()
            chunk[1] = (linkFrameId and 0xFF).toByte()
            chunk[2] = chunkIndex.toByte()
            chunk[3] = chunkTotal.toByte()
            wireFrame.copyInto(
                chunk,
                destinationOffset = LINK_HEADER_BYTES,
                startIndex = offset,
                endIndex =
                    offset + sliceLen,
            )
            chunks += chunk
            offset += sliceLen
        }
        return chunks
    }

    /**
     * Parses a single BLE GATT chunk without allocating beyond the payload copy.
     */
    public fun decodeChunk(chunkBytes: ByteArray): DecodedLinkChunk? {
        val validHeader = chunkBytes.size > LINK_HEADER_BYTES
        return if (!validHeader) {
            null
        } else {
            val linkFrameId = ((chunkBytes[0].toInt() and 0xFF) shl 8) or (chunkBytes[1].toInt() and 0xFF)
            val chunkIndex = chunkBytes[2].toInt() and 0xFF
            val chunkTotal = chunkBytes[3].toInt() and 0xFF
            if (chunkTotal in 1..MAX_LINK_CHUNKS && chunkIndex in 0 until chunkTotal) {
                DecodedLinkChunk(
                    linkFrameId = linkFrameId,
                    chunkIndex = chunkIndex,
                    chunkTotal = chunkTotal,
                    payload = chunkBytes.copyOfRange(LINK_HEADER_BYTES, chunkBytes.size),
                )
            } else {
                null
            }
        }
    }
}

public data class DecodedLinkChunk(
    val linkFrameId: Int,
    val chunkIndex: Int,
    val chunkTotal: Int,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedLinkChunk) return false
        return linkFrameId == other.linkFrameId &&
            chunkIndex == other.chunkIndex &&
            chunkTotal == other.chunkTotal &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = linkFrameId
        result = 31 * result + chunkIndex
        result = 31 * result + chunkTotal
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Bounded per-peer link-layer chunk reassembler (`B1.2`).
 * Drops malformed, oversized, or timed-out link assemblies without affecting higher-layer dedupe.
 */
public class BleLinkReassembler(
    private val maxWireFrameBytes: Int = BleMeshTransportModule.DEFAULT_MAX_PAYLOAD_BYTES,
    private val maxActiveAssembliesPerPeer: Int = 4,
    private val assemblyTimeoutMs: Long = 10_000L,
) {
    private data class AssemblyKey(
        val peerToken: String,
        val linkFrameId: Int,
    )

    private class PendingAssembly(
        val chunkTotal: Int,
        val firstSeenMs: Long,
        val chunks: Array<ByteArray?> = arrayOfNulls(chunkTotal),
        var receivedCount: Int = 0,
        var accumulatedBytes: Int = 0,
    )

    private val assemblies = LinkedHashMap<AssemblyKey, PendingAssembly>()

    @Synchronized
    public fun acceptChunk(
        peerToken: String,
        chunkBytes: ByteArray,
        nowMonotonicMs: Long,
    ): ByteArray? {
        pruneExpired(nowMonotonicMs)
        val decoded = BleLinkFrameCodec.decodeChunk(chunkBytes)
        return when {
            decoded == null -> null
            decoded.chunkTotal == 1 ->
                decoded.payload.takeIf { it.size <= maxWireFrameBytes }
            else -> acceptMultiChunk(peerToken, decoded, nowMonotonicMs)
        }
    }

    private fun acceptMultiChunk(
        peerToken: String,
        decoded: DecodedLinkChunk,
        nowMonotonicMs: Long,
    ): ByteArray? {
        val key = AssemblyKey(peerToken, decoded.linkFrameId)
        val existing = assemblies[key]
        return if (existing != null && existing.chunkTotal != decoded.chunkTotal) {
            assemblies.remove(key)
            null
        } else {
            val pending =
                existing ?: run {
                    evictPeerOverflow(peerToken)
                    PendingAssembly(chunkTotal = decoded.chunkTotal, firstSeenMs = nowMonotonicMs).also {
                        assemblies[key] = it
                    }
                }
            integrateChunk(key, pending, decoded)
        }
    }

    @Synchronized
    public fun clearPeer(peerToken: String) {
        val iterator = assemblies.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().key.peerToken == peerToken) {
                iterator.remove()
            }
        }
    }

    @Synchronized
    public fun clearAll() {
        assemblies.clear()
    }

    private fun integrateChunk(
        key: AssemblyKey,
        pending: PendingAssembly,
        decoded: DecodedLinkChunk,
    ): ByteArray? {
        val accepted = recordChunkIntoAssembly(key, pending, decoded)
        return if (accepted && pending.receivedCount == pending.chunkTotal) {
            assemblies.remove(key)
            val combined = ByteBuffer.allocate(pending.accumulatedBytes)
            pending.chunks.forEach { slice -> combined.put(requireNotNull(slice)) }
            combined.array()
        } else {
            null
        }
    }

    private fun recordChunkIntoAssembly(
        key: AssemblyKey,
        pending: PendingAssembly,
        decoded: DecodedLinkChunk,
    ): Boolean {
        val prior = pending.chunks[decoded.chunkIndex]
        val valid =
            when {
                prior == null && pending.accumulatedBytes + decoded.payload.size <= maxWireFrameBytes -> {
                    pending.chunks[decoded.chunkIndex] = decoded.payload
                    pending.receivedCount += 1
                    pending.accumulatedBytes += decoded.payload.size
                    true
                }
                prior != null && prior.contentEquals(decoded.payload) -> true
                else -> {
                    assemblies.remove(key)
                    false
                }
            }
        return valid
    }

    private fun pruneExpired(nowMonotonicMs: Long) {
        val iterator = assemblies.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMonotonicMs - iterator.next().value.firstSeenMs > assemblyTimeoutMs) {
                iterator.remove()
            }
        }
    }

    private fun evictPeerOverflow(peerToken: String) {
        var countForPeer = assemblies.keys.count { it.peerToken == peerToken }
        val iterator = assemblies.entries.iterator()
        while (countForPeer >= maxActiveAssembliesPerPeer && iterator.hasNext()) {
            if (iterator.next().key.peerToken == peerToken) {
                iterator.remove()
                countForPeer -= 1
            }
        }
    }
}
