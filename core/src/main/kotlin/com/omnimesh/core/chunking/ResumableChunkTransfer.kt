package com.omnimesh.core.chunking

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.TransportKind
import com.omnimesh.core.store.Bytes

/**
 * Phase 3 Resumable Large-Transfer Manifest & Chunk Verification (`docs/OmniMesh-Project-Doc.md` §10 Phase 3).
 *
 * Enforces fast-path-only policy: large transfers are permitted ONLY on Wi-Fi or opted-in
 * non-slow-link Internet (never on BLE, LoRa, Audio, or Satellite slow-link).
 */
public data class ChunkManifest(
    val transferId: Bytes,
    val fileName: String,
    val mimeType: String,
    val totalBytes: Long,
    val chunkSize: Int,
    val chunkHashesSha256: List<Bytes>,
    val totalHashSha256: Bytes,
) {
    public val chunkCount: Int
        get() = chunkHashesSha256.size
}

public object LargeTransferPolicy {
    public fun isEligibleForLargeTransfer(
        transport: TransportKind,
        internetMode: InternetMode,
        isSatelliteSlowLink: Boolean = false,
    ): Boolean =
        when (transport) {
            TransportKind.WIFI -> true
            TransportKind.INTERNET_NOSTR -> internetMode != InternetMode.OFF && !isSatelliteSlowLink
            else -> false
        }
}

public class ResumableChunkSplitter(
    private val crypto: CryptoBackend,
    public val chunkSize: Int = 16 * 1024,
) {
    public fun createManifestAndChunks(
        fileName: String,
        mimeType: String,
        data: ByteArray,
        transferId: Bytes = Bytes.copyOf(crypto.randomBytes(16)),
    ): Pair<ChunkManifest, List<Bytes>> {
        require(data.isNotEmpty()) { "Transfer data must not be empty" }
        val chunks = mutableListOf<Bytes>()
        val hashes = mutableListOf<Bytes>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + chunkSize, data.size)
            val slice = data.copyOfRange(offset, end)
            chunks.add(Bytes.copyOf(slice))
            hashes.add(Bytes.copyOf(crypto.sha256(slice)))
            offset = end
        }
        val manifest =
            ChunkManifest(
                transferId = transferId,
                fileName = fileName,
                mimeType = mimeType,
                totalBytes = data.size.toLong(),
                chunkSize = chunkSize,
                chunkHashesSha256 = hashes,
                totalHashSha256 = Bytes.copyOf(crypto.sha256(data)),
            )
        return manifest to chunks
    }
}

public class ResumableChunkReceiver(
    private val crypto: CryptoBackend,
    public val manifest: ChunkManifest,
) {
    private val received = arrayOfNulls<ByteArray>(manifest.chunkCount)

    /** Bitset summary of received chunks so interrupted transfers resume cleanly. */
    public fun receiptBitmap(): BooleanArray = BooleanArray(manifest.chunkCount) { received[it] != null }

    public fun missingChunkIndices(): List<Int> = (0 until manifest.chunkCount).filter { received[it] == null }

    public fun acceptChunk(
        chunkIndex: Int,
        chunkBytes: ByteArray,
    ): Boolean {
        val valid =
            chunkIndex in 0 until manifest.chunkCount &&
                Bytes.copyOf(crypto.sha256(chunkBytes)) == manifest.chunkHashesSha256[chunkIndex]
        if (valid) {
            received[chunkIndex] = chunkBytes.copyOf()
        }
        return valid
    }

    public fun assembleIfComplete(): ByteArray? {
        if (received.any { it == null }) return null
        val out = ByteArray(manifest.totalBytes.toInt())
        var offset = 0
        for (part in received) {
            val bytes = part!!
            System.arraycopy(bytes, 0, out, offset, bytes.size)
            offset += bytes.size
        }
        val fullHash = Bytes.copyOf(crypto.sha256(out))
        return if (fullHash == manifest.totalHashSha256) out else null
    }
}
