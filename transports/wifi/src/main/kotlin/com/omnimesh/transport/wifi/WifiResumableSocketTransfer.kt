package com.omnimesh.transport.wifi

import com.omnimesh.core.chunking.ChunkManifest
import com.omnimesh.core.chunking.ResumableChunkReceiver
import com.omnimesh.core.chunking.ResumableChunkSplitter
import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.store.Bytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

public data class WifiTransferOutcome(
    val completed: Boolean,
    val chunksSentThisAttempt: Int,
    val totalChunks: Int,
    val errorReason: String? = null,
)

/**
 * Phase 3 Resumable TCP socket server for Wi-Fi Direct / Wi-Fi Aware bulk transfers.
 *
 * Uses Person A's [ResumableChunkReceiver] (per-chunk and full-file SHA-256 verification) and
 * Person B's [WifiUpgradeCoordinator] to retain partial chunk bitmaps across disconnects so
 * interrupted transfers resume from the exact missing chunks without re-sending verified data.
 */
public class WifiResumableServer(
    private val crypto: CryptoBackend,
    public val coordinator: WifiUpgradeCoordinator = WifiUpgradeCoordinator(),
    private val onTransferCompleted: suspend (ChunkManifest, ByteArray) -> Unit = { _, _ -> },
) {
    private val activeReceivers = ConcurrentHashMap<Bytes, ResumableChunkReceiver>()
    private val completedFiles = ConcurrentHashMap<Bytes, ByteArray>()

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    public val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    public fun completedBytesFor(transferId: Bytes): ByteArray? = completedFiles[transferId]?.copyOf()

    public fun missingChunksFor(transferId: Bytes): List<Int> =
        activeReceivers[transferId]?.missingChunkIndices().orEmpty()

    public fun start(
        scope: CoroutineScope,
        port: Int = DEFAULT_TRANSFER_PORT,
    ): Int {
        if (serverSocket != null) return boundPort
        val socket =
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
        serverSocket = socket
        acceptJob =
            scope.launch(Dispatchers.IO) {
                while (isActive && !socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    launch(Dispatchers.IO) { handleClient(client) }
                }
            }
        return socket.localPort
    }

    public fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = SOCKET_TIMEOUT_MS
            val input = DataInputStream(client.getInputStream())
            val output = DataOutputStream(client.getOutputStream())
            val manifest = runCatching { readManifest(input) }.getOrNull() ?: return
            val receiver =
                activeReceivers.computeIfAbsent(manifest.transferId) {
                    ResumableChunkReceiver(crypto, manifest)
                }
            syncCoordinatorStart(manifest, receiver)
            writeBitmap(output, receiver.receiptBitmap())
            receiveMissingChunks(input, output, manifest, receiver)
        }
    }

    private fun syncCoordinatorStart(
        manifest: ChunkManifest,
        receiver: ResumableChunkReceiver,
    ) {
        val bitmap = receiver.receiptBitmap()
        val alreadyHave = bitmap.indices.filter { bitmap[it] }.toSet()
        coordinator.beginUpgrade(
            peerHint = "wifi-direct",
            manifest =
                ResumableTransferManifest(
                    transferId = manifest.transferId.toHexLower(),
                    totalBytes = manifest.totalBytes,
                    chunkSizeBytes = manifest.chunkSize,
                    chunkCount = manifest.chunkCount,
                    sha256Hex = manifest.totalHashSha256.toHexLower(),
                ),
            previouslyReceivedChunks = alreadyHave,
        )
        coordinator.onWifiLinkConnected()
    }

    private suspend fun receiveMissingChunks(
        input: DataInputStream,
        output: DataOutputStream,
        manifest: ChunkManifest,
        receiver: ResumableChunkReceiver,
    ) {
        var keepReading = true
        while (keepReading && receiver.missingChunkIndices().isNotEmpty()) {
            keepReading = readAndAckSingleChunk(input, output, receiver)
        }
        if (keepReading) {
            val assembled = receiver.assembleIfComplete()
            val verified = assembled != null
            output.writeByte(FRAME_DONE)
            output.writeBoolean(verified)
            output.flush()
            if (assembled != null) {
                completedFiles[manifest.transferId] = assembled
                onTransferCompleted(manifest, assembled)
            }
        }
    }

    private fun readAndAckSingleChunk(
        input: DataInputStream,
        output: DataOutputStream,
        receiver: ResumableChunkReceiver,
    ): Boolean {
        val frameType = runCatching { input.readByte().toInt() }.getOrNull()
        val chunkIndex = if (frameType == FRAME_CHUNK) runCatching { input.readInt() }.getOrNull() else null
        val len = if (chunkIndex != null) runCatching { input.readInt() }.getOrNull() else null
        val payload =
            if (len != null && len in 1..MAX_CHUNK_BYTES) {
                runCatching { ByteArray(len).also { input.readFully(it) } }.getOrNull()
            } else {
                null
            }
        val accepted =
            if (chunkIndex != null && payload != null) {
                receiver.acceptChunk(chunkIndex, payload).also { ok ->
                    if (ok) coordinator.recordChunkReceived(chunkIndex)
                }
            } else {
                false
            }
        if (chunkIndex != null) {
            runCatching {
                output.writeByte(FRAME_ACK)
                output.writeInt(chunkIndex)
                output.writeBoolean(accepted)
                output.flush()
            }
        }
        return chunkIndex != null && payload != null
    }

    public companion object {
        public const val DEFAULT_TRANSFER_PORT: Int = 49_490
        internal const val MAGIC_HEADER: Int = 0x4F4D5731 // "OMW1"
        internal const val FRAME_CHUNK: Int = 0x02
        internal const val FRAME_ACK: Int = 0x03
        internal const val FRAME_DONE: Int = 0x04
        private const val MAX_CHUNK_BYTES: Int = 256 * 1024
        private const val SOCKET_TIMEOUT_MS: Int = 15_000

        internal fun writeManifest(
            output: DataOutputStream,
            manifest: ChunkManifest,
        ) {
            output.writeInt(MAGIC_HEADER)
            val idBytes = manifest.transferId.toByteArray()
            output.writeInt(idBytes.size)
            output.write(idBytes)
            output.writeUTF(manifest.fileName)
            output.writeUTF(manifest.mimeType)
            output.writeLong(manifest.totalBytes)
            output.writeInt(manifest.chunkSize)
            output.writeInt(manifest.chunkCount)
            for (hash in manifest.chunkHashesSha256) {
                output.write(hash.toByteArray())
            }
            output.write(manifest.totalHashSha256.toByteArray())
            output.flush()
        }

        internal fun readManifest(input: DataInputStream): ChunkManifest {
            require(input.readInt() == MAGIC_HEADER) { "Invalid Wi-Fi transfer magic" }
            val idLen = input.readInt()
            require(idLen in 1..64) { "Invalid transferId length" }
            val idBytes = ByteArray(idLen).also { input.readFully(it) }
            val fileName = input.readUTF()
            val mimeType = input.readUTF()
            val totalBytes = input.readLong()
            val chunkSize = input.readInt()
            val chunkCount = input.readInt()
            require(chunkCount in 1..4096) { "Invalid chunkCount" }
            val hashes =
                List(chunkCount) {
                    Bytes.copyOf(ByteArray(32).also { input.readFully(it) })
                }
            val totalHash = Bytes.copyOf(ByteArray(32).also { input.readFully(it) })
            return ChunkManifest(
                transferId = Bytes.copyOf(idBytes),
                fileName = fileName,
                mimeType = mimeType,
                totalBytes = totalBytes,
                chunkSize = chunkSize,
                chunkHashesSha256 = hashes,
                totalHashSha256 = totalHash,
            )
        }

        internal fun writeBitmap(
            output: DataOutputStream,
            bitmap: BooleanArray,
        ) {
            output.writeInt(bitmap.size)
            for (bit in bitmap) {
                output.writeBoolean(bit)
            }
            output.flush()
        }

        internal fun readBitmap(input: DataInputStream): BooleanArray {
            val count = input.readInt()
            require(count in 1..4096) { "Invalid bitmap count" }
            return BooleanArray(count) { input.readBoolean() }
        }
    }
}

/**
 * Phase 3 Resumable TCP socket client that negotiates the server's received-chunk bitmap and
 * transmits only missing chunks (tolerating mid-transfer disconnects cleanly).
 */
public class WifiResumableClient(
    private val crypto: CryptoBackend,
    private val chunkSize: Int = 16 * 1024,
) {
    public fun prepareTransfer(
        fileName: String,
        mimeType: String,
        data: ByteArray,
    ): Pair<ChunkManifest, List<Bytes>> =
        ResumableChunkSplitter(crypto, chunkSize).createManifestAndChunks(fileName, mimeType, data)

    public suspend fun sendResumable(
        host: String,
        port: Int,
        manifest: ChunkManifest,
        chunks: List<Bytes>,
        disconnectAfterChunksForTest: Int? = null,
    ): WifiTransferOutcome =
        withContext(Dispatchers.IO) {
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    socket.soTimeout = READ_TIMEOUT_MS
                    val output = DataOutputStream(socket.getOutputStream())
                    val input = DataInputStream(socket.getInputStream())
                    WifiResumableServer.writeManifest(output, manifest)
                    val remoteBitmap = WifiResumableServer.readBitmap(input)
                    streamMissingChunks(input, output, manifest, chunks, remoteBitmap, disconnectAfterChunksForTest)
                }
            }.getOrElse { err ->
                WifiTransferOutcome(
                    completed = false,
                    chunksSentThisAttempt = 0,
                    totalChunks = manifest.chunkCount,
                    errorReason = err.message ?: "Wi-Fi socket transfer failed",
                )
            }
        }

    @Suppress("LongParameterList")
    private fun streamMissingChunks(
        input: DataInputStream,
        output: DataOutputStream,
        manifest: ChunkManifest,
        chunks: List<Bytes>,
        remoteBitmap: BooleanArray,
        disconnectAfterChunksForTest: Int?,
    ): WifiTransferOutcome {
        val missingIndices = chunks.indices.filterNot { idx -> idx < remoteBitmap.size && remoteBitmap[idx] }
        var sentCount = 0
        var failureReason: String? = null
        val iter = missingIndices.iterator()
        while (iter.hasNext() && failureReason == null) {
            val idx = iter.next()
            val acked = sendSingleChunkAndAwaitAck(input, output, idx, chunks[idx].toByteArray())
            if (!acked) {
                failureReason = "Chunk $idx rejected by receiver"
            } else {
                sentCount += 1
                if (disconnectAfterChunksForTest != null && sentCount >= disconnectAfterChunksForTest) {
                    failureReason = "Simulated disconnect after $sentCount"
                }
            }
        }
        return buildTransferOutcome(input, manifest, sentCount, failureReason)
    }

    private fun sendSingleChunkAndAwaitAck(
        input: DataInputStream,
        output: DataOutputStream,
        idx: Int,
        raw: ByteArray,
    ): Boolean {
        output.writeByte(WifiResumableServer.FRAME_CHUNK)
        output.writeInt(idx)
        output.writeInt(raw.size)
        output.write(raw)
        output.flush()
        val ackType = input.readByte().toInt()
        val ackIdx = input.readInt()
        val ackOk = input.readBoolean()
        return ackType == WifiResumableServer.FRAME_ACK && ackIdx == idx && ackOk
    }

    private fun buildTransferOutcome(
        input: DataInputStream,
        manifest: ChunkManifest,
        sentCount: Int,
        failureReason: String?,
    ): WifiTransferOutcome =
        if (failureReason != null) {
            WifiTransferOutcome(false, sentCount, manifest.chunkCount, failureReason)
        } else {
            val doneType = input.readByte().toInt()
            val verified = doneType == WifiResumableServer.FRAME_DONE && input.readBoolean()
            WifiTransferOutcome(
                completed = verified,
                chunksSentThisAttempt = sentCount,
                totalChunks = manifest.chunkCount,
                errorReason = if (verified) null else "Final SHA-256 verification failed",
            )
        }

    private companion object {
        private const val CONNECT_TIMEOUT_MS: Int = 10_000
        private const val READ_TIMEOUT_MS: Int = 15_000
    }
}
