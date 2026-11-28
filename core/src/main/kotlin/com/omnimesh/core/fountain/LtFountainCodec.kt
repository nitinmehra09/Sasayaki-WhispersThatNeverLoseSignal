package com.omnimesh.core.fountain

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.store.Bytes
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * Single rateless Luby Transform (LT) fountain-coded QR frame (`docs/OmniMesh-Project-Doc.md` §6.7 & §10 Phase 2).
 */
public data class FountainFrame(
    val transferId: Bytes,
    val totalBytes: Int,
    val sha256: Bytes,
    val blockSize: Int,
    val blockCount: Int,
    val frameIndex: Int,
    val blockIndices: IntArray,
    val payload: Bytes,
) {
    public fun encodeBytes(): ByteArray {
        val buf =
            ByteBuffer
                .allocate(16 + 4 + 32 + 2 + 2 + 4 + 2 + blockIndices.size * 2 + payload.size)
                .order(ByteOrder.BIG_ENDIAN)
        buf.put(transferId.toByteArray())
        buf.putInt(totalBytes)
        buf.put(sha256.toByteArray())
        buf.putShort(blockSize.toShort())
        buf.putShort(blockCount.toShort())
        buf.putInt(frameIndex)
        buf.putShort(blockIndices.size.toShort())
        for (idx in blockIndices) buf.putShort(idx.toShort())
        buf.put(payload.toByteArray())
        return buf.array()
    }

    public companion object {
        public fun decodeBytes(raw: ByteArray): FountainFrame {
            require(raw.size >= 62) { "Truncated fountain frame" }
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
            val transferId = Bytes.copyOf(ByteArray(16).also { buf.get(it) })
            val totalBytes = buf.getInt()
            val sha256 = Bytes.copyOf(ByteArray(32).also { buf.get(it) })
            val blockSize = buf.getShort().toInt() and 0xFFFF
            val blockCount = buf.getShort().toInt() and 0xFFFF
            val frameIndex = buf.getInt()
            val deg = buf.getShort().toInt() and 0xFFFF
            require(totalBytes in 1..LtFountainEncoder.MAX_TRANSFER_BYTES) {
                "Invalid fountain totalBytes: $totalBytes"
            }
            require(blockSize in LtFountainEncoder.MIN_BLOCK_SIZE..LtFountainEncoder.MAX_BLOCK_SIZE) {
                "Invalid fountain blockSize: $blockSize"
            }
            val expectedBlocks = (totalBytes + blockSize - 1) / blockSize
            require(blockCount == expectedBlocks && frameIndex >= 0) {
                "Invalid fountain blockCount or frameIndex"
            }
            require(deg in 1..blockCount && buf.remaining() == deg * 2 + blockSize) {
                "Malformed fountain degree/payload"
            }
            val indices = IntArray(deg) { buf.getShort().toInt() and 0xFFFF }
            require(indices.all { it in 0 until blockCount }) { "Fountain block index out of range" }
            val payload = Bytes.copyOf(ByteArray(blockSize).also { buf.get(it) })
            return FountainFrame(transferId, totalBytes, sha256, blockSize, blockCount, frameIndex, indices, payload)
        }
    }
}

/**
 * Rateless LT Fountain Encoder for Animated QR streams (300–600 B frames, 4–16 KB transfer range).
 * First emits systematic single-block drops (`0..K-1`), then XOR-coded repair droplets indefinitely.
 */
public class LtFountainEncoder(
    private val crypto: CryptoBackend,
    private val data: ByteArray,
    public val blockSize: Int = 400,
    public val transferId: Bytes = Bytes.copyOf(crypto.randomBytes(16)),
) {
    init {
        require(data.size in 1..MAX_TRANSFER_BYTES) { "Transfer size must be 1..$MAX_TRANSFER_BYTES bytes" }
        require(blockSize in MIN_BLOCK_SIZE..MAX_BLOCK_SIZE) { "blockSize must be $MIN_BLOCK_SIZE..$MAX_BLOCK_SIZE" }
    }

    public val blockCount: Int = (data.size + blockSize - 1) / blockSize
    public val sha256: Bytes = Bytes.copyOf(crypto.sha256(data))
    private val blocks: List<ByteArray> =
        (0 until blockCount).map { i ->
            val start = i * blockSize
            val end = minOf(start + blockSize, data.size)
            ByteArray(blockSize).also { dst ->
                System.arraycopy(data, start, dst, 0, end - start)
            }
        }

    public fun generateFrame(frameIndex: Int): FountainFrame {
        require(frameIndex >= 0) { "frameIndex must be non-negative" }
        val indices: IntArray =
            when {
                frameIndex < blockCount -> intArrayOf(frameIndex)
                blockCount >= 2 && frameIndex < blockCount * 2 -> {
                    val a = frameIndex - blockCount
                    val b = (a + 1) % blockCount
                    intArrayOf(minOf(a, b), maxOf(a, b))
                }
                else -> {
                    val seed =
                        frameIndex.toLong() * 0x9E3779B97F4A7C15UL.toLong() xor transferId.hashCode().toLong()
                    val rng = Random(seed)
                    val degree = chooseDegree(blockCount, rng)
                    val chosen = LinkedHashSet<Int>(degree)
                    while (chosen.size < degree) {
                        chosen.add(rng.nextInt(blockCount))
                    }
                    chosen.sorted().toIntArray()
                }
            }

        val xorPayload = ByteArray(blockSize)
        for (idx in indices) {
            val block = blocks[idx]
            for (b in 0 until blockSize) {
                xorPayload[b] = (xorPayload[b].toInt() xor block[b].toInt()).toByte()
            }
        }
        return FountainFrame(
            transferId = transferId,
            totalBytes = data.size,
            sha256 = sha256,
            blockSize = blockSize,
            blockCount = blockCount,
            frameIndex = frameIndex,
            blockIndices = indices,
            payload = Bytes.copyOf(xorPayload),
        )
    }

    private fun chooseDegree(
        k: Int,
        rng: Random,
    ): Int {
        if (k <= 1) return 1
        // Practical lightweight Soliton-inspired degree distribution biased toward degrees 1, 2, 3
        val r = rng.nextDouble()
        return when {
            r < 0.15 -> 1
            r < 0.65 -> minOf(2, k)
            r < 0.88 -> minOf(3, k)
            else -> minOf(rng.nextInt(2, minOf(k + 1, 6)), k)
        }
    }

    public companion object {
        public const val MIN_BLOCK_SIZE: Int = 64
        public const val MAX_BLOCK_SIZE: Int = 600
        public const val MAX_TRANSFER_BYTES: Int = 32 * 1024
    }
}

/**
 * Peeling belief-propagation LT Fountain Decoder with progress tracking and resume support.
 */
public class LtFountainDecoder(
    private val crypto: CryptoBackend,
) {
    private class PendingDroplet(
        val indices: MutableSet<Int>,
        val data: ByteArray,
    )

    public var transferId: Bytes? = null
        private set
    private var totalBytes: Int = 0
    private var expectedSha256: Bytes? = null
    private var blockSize: Int = 0
    private var blockCount: Int = 0
    private val solvedBlocks = LinkedHashMap<Int, ByteArray>()
    private val pendingDroplets = mutableListOf<PendingDroplet>()
    private var completedBytes: ByteArray? = null

    public fun progress(): Double = if (blockCount == 0) 0.0 else solvedBlocks.size.toDouble() / blockCount.toDouble()

    public fun isComplete(): Boolean = completedBytes != null

    public fun addFrame(frame: FountainFrame): ByteArray? {
        if (completedBytes == null) {
            ingestFrame(frame)
            if (solvedBlocks.size == blockCount) {
                completedBytes = assembleVerifiedBytes()
            }
        }
        return completedBytes?.copyOf()
    }

    private fun ingestFrame(frame: FountainFrame) {
        if (transferId == null) {
            transferId = frame.transferId
            totalBytes = frame.totalBytes
            expectedSha256 = frame.sha256
            blockSize = frame.blockSize
            blockCount = frame.blockCount
        } else {
            require(
                transferId == frame.transferId &&
                    totalBytes == frame.totalBytes &&
                    expectedSha256 == frame.sha256 &&
                    blockSize == frame.blockSize &&
                    blockCount == frame.blockCount,
            ) { "Fountain frame metadata mismatch" }
        }

        val droplet = PendingDroplet(frame.blockIndices.toMutableSet(), frame.payload.toByteArray())
        reduceWithSolved(droplet)
        if (droplet.indices.size == 1) {
            solveAndPropagate(droplet.indices.first(), droplet.data)
        } else if (droplet.indices.size > 1) {
            pendingDroplets.add(droplet)
        }
    }

    private fun assembleVerifiedBytes(): ByteArray {
        val out = ByteArray(totalBytes)
        for (i in 0 until blockCount) {
            val block = solvedBlocks[i]!!
            val start = i * blockSize
            val len = minOf(blockSize, totalBytes - start)
            System.arraycopy(block, 0, out, start, len)
        }
        val actualHash = Bytes.copyOf(crypto.sha256(out))
        require(actualHash == expectedSha256) { "Fountain decoded SHA-256 mismatch" }
        return out
    }

    private fun reduceWithSolved(droplet: PendingDroplet) {
        val it = droplet.indices.iterator()
        while (it.hasNext()) {
            val idx = it.next()
            val solved = solvedBlocks[idx]
            if (solved != null) {
                for (b in 0 until blockSize) {
                    droplet.data[b] = (droplet.data[b].toInt() xor solved[b].toInt()).toByte()
                }
                it.remove()
            }
        }
    }

    private fun solveAndPropagate(
        index: Int,
        blockData: ByteArray,
    ) {
        val queue = ArrayDeque<Pair<Int, ByteArray>>()
        queue.add(index to blockData)
        while (queue.isNotEmpty()) {
            val (solvedIdx, solvedData) = queue.removeFirst()
            if (solvedBlocks.containsKey(solvedIdx)) continue
            solvedBlocks[solvedIdx] = solvedData.copyOf()

            val iter = pendingDroplets.iterator()
            while (iter.hasNext()) {
                val d = iter.next()
                if (d.indices.remove(solvedIdx)) {
                    for (b in 0 until blockSize) {
                        d.data[b] = (d.data[b].toInt() xor solvedData[b].toInt()).toByte()
                    }
                    if (d.indices.size == 1) {
                        queue.add(d.indices.first() to d.data)
                        iter.remove()
                    } else if (d.indices.isEmpty()) {
                        iter.remove()
                    }
                }
            }
        }
    }
}
