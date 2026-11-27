package com.omnimesh.transport.qr

import com.omnimesh.core.crypto.CryptoBackend
import com.omnimesh.core.fountain.FountainFrame
import com.omnimesh.core.fountain.LtFountainDecoder
import com.omnimesh.core.fountain.LtFountainEncoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Base64

/**
 * Single animated QR frame envelope matching `OmniMesh-Project-Doc.md` Phase 2:
 * transfer ID, total payload length, expected SHA-256 hash, frame index, and fountain droplet bytes.
 */
public data class AnimatedQrFrame(
    val transferId: String,
    val totalLengthBytes: Int,
    val expectedHashHex: String,
    val frameIndex: Int,
    val minRequiredFrames: Int,
    val payloadBytes: ByteArray,
) {
    public fun encodeToQrText(): String {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes)
        return "$QR_FRAME_PREFIX|$transferId|$totalLengthBytes|$expectedHashHex|$frameIndex|$minRequiredFrames|$encoded"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AnimatedQrFrame) return false
        return transferId == other.transferId &&
            totalLengthBytes == other.totalLengthBytes &&
            expectedHashHex == other.expectedHashHex &&
            frameIndex == other.frameIndex &&
            minRequiredFrames == other.minRequiredFrames &&
            payloadBytes.contentEquals(other.payloadBytes)
    }

    override fun hashCode(): Int {
        var result = transferId.hashCode()
        result = 31 * result + totalLengthBytes
        result = 31 * result + expectedHashHex.hashCode()
        result = 31 * result + frameIndex
        result = 31 * result + minRequiredFrames
        result = 31 * result + payloadBytes.contentHashCode()
        return result
    }

    public companion object {
        public const val QR_FRAME_PREFIX: String = "OMQR1"
        public const val MIN_FRAME_BYTES: Int = 300
        public const val MAX_FRAME_BYTES: Int = 600
        public const val MAX_TRANSFER_BYTES: Int = 16 * 1024

        public fun decodeFromQrText(text: String): AnimatedQrFrame? {
            val parts = text.trim().split('|')
            return if (parts.size == 7 && parts[0] == QR_FRAME_PREFIX) {
                buildFrameFromParts(parts)
            } else {
                null
            }
        }

        private fun buildFrameFromParts(parts: List<String>): AnimatedQrFrame? {
            val totalLen = parts[2].toIntOrNull()?.takeIf { it in 1..MAX_TRANSFER_BYTES }
            val frameIdx = parts[4].toIntOrNull()?.takeIf { it >= 0 }
            val minFrames = parts[5].toIntOrNull()?.takeIf { it >= 1 }
            val payload =
                runCatching {
                    Base64.getUrlDecoder().decode(
                        parts[6],
                    )
                }.getOrNull()?.takeIf { it.isNotEmpty() }
            val allPresent = totalLen != null && frameIdx != null && minFrames != null
            return if (allPresent && payload != null) {
                AnimatedQrFrame(
                    transferId = parts[1],
                    totalLengthBytes = requireNotNull(totalLen),
                    expectedHashHex = parts[3],
                    frameIndex = requireNotNull(frameIdx),
                    minRequiredFrames = requireNotNull(minFrames),
                    payloadBytes = payload,
                )
            } else {
                null
            }
        }
    }
}

public data class AnimatedQrReceiveProgress(
    val transferId: String? = null,
    val receivedUniqueFrames: Int = 0,
    val minRequiredFrames: Int = 0,
    val totalLengthBytes: Int = 0,
    val isPaused: Boolean = false,
    val isComplete: Boolean = false,
) {
    public val progressFraction: Float
        get() =
            if (minRequiredFrames <= 0) {
                0f
            } else {
                (receivedUniqueFrames.toFloat() / minRequiredFrames.toFloat()).coerceIn(0f, 1f)
            }
}

/**
 * Bridge invoked once sufficient unique fountain frames are collected so Person A's Phase 2
 * LT/Raptor decoder reconstructs and verifies the payload hash.
 */
public fun interface FountainDecoderBridge {
    public fun tryReconstruct(
        expectedLengthBytes: Int,
        expectedHashHex: String,
        frames: List<AnimatedQrFrame>,
    ): ByteArray?
}

/**
 * Phase 2 Animated QR scan/show session controller with dropped-frame tolerance,
 * progress reporting, and pause/resume support (`OmniMesh-Project-Doc.md` Phase 2).
 */
public class AnimatedQrTransferController(
    private val decoderBridge: FountainDecoderBridge,
) {
    private val collectedByIndex = LinkedHashMap<Int, AnimatedQrFrame>()
    private var activeTransferId: String? = null
    private var activeTotalLength: Int = 0
    private var activeHashHex: String = ""
    private var activeMinRequired: Int = 0
    private var paused: Boolean = false
    private var completedPayload: ByteArray? = null

    private val _progress = MutableStateFlow(AnimatedQrReceiveProgress())
    public val progress: StateFlow<AnimatedQrReceiveProgress> = _progress.asStateFlow()

    public fun pause() {
        paused = true
        emitProgress()
    }

    public fun resume() {
        paused = false
        emitProgress()
    }

    public fun reset() {
        collectedByIndex.clear()
        activeTransferId = null
        activeTotalLength = 0
        activeHashHex = ""
        activeMinRequired = 0
        paused = false
        completedPayload = null
        emitProgress()
    }

    /**
     * Accepts a scanned QR text string. Silently ignores duplicate or out-of-order frames
     * and returns reconstructed bytes as soon as [decoderBridge] succeeds.
     */
    public fun onScannedQrText(qrText: String): ByteArray? {
        if (!paused && completedPayload == null) {
            val frame = AnimatedQrFrame.decodeFromQrText(qrText)
            if (frame != null) {
                integrateFrame(frame)
            }
        }
        return completedPayload
    }

    private fun integrateFrame(frame: AnimatedQrFrame) {
        if (activeTransferId == null) {
            activeTransferId = frame.transferId
            activeTotalLength = frame.totalLengthBytes
            activeHashHex = frame.expectedHashHex
            activeMinRequired = frame.minRequiredFrames
        }
        val matchesTransfer =
            frame.transferId == activeTransferId &&
                frame.totalLengthBytes == activeTotalLength &&
                frame.expectedHashHex == activeHashHex
        if (matchesTransfer && !collectedByIndex.containsKey(frame.frameIndex)) {
            collectedByIndex[frame.frameIndex] = frame
            if (collectedByIndex.size >= activeMinRequired) {
                completedPayload =
                    decoderBridge.tryReconstruct(
                        expectedLengthBytes = activeTotalLength,
                        expectedHashHex = activeHashHex,
                        frames = collectedByIndex.values.toList(),
                    )
            }
            emitProgress()
        }
    }

    private fun emitProgress() {
        _progress.value =
            AnimatedQrReceiveProgress(
                transferId = activeTransferId,
                receivedUniqueFrames = collectedByIndex.size,
                minRequiredFrames = activeMinRequired,
                totalLengthBytes = activeTotalLength,
                isPaused = paused,
                isComplete = completedPayload != null,
            )
    }

    public companion object {
        public const val TRANSPORT_ID: String = "qr-optical"

        /**
         * Encodes [payloadBytes] into animated QR frames backed by Person A's real rateless
         * [LtFountainEncoder] (`blockCount` systematic drops + [repairFrameCount] XOR droplets).
         */
        public fun encodePayloadToQrFrames(
            crypto: CryptoBackend,
            payloadBytes: ByteArray,
            blockSize: Int = 400,
            repairFrameCount: Int = 6,
        ): List<AnimatedQrFrame> {
            val encoder = LtFountainEncoder(crypto = crypto, data = payloadBytes, blockSize = blockSize)
            val totalFrames = encoder.blockCount + repairFrameCount.coerceAtLeast(0)
            val transferIdHex = encoder.transferId.toHexLower()
            val shaHex = encoder.sha256.toHexLower()
            return (0 until totalFrames).map { idx ->
                val droplet = encoder.generateFrame(idx)
                AnimatedQrFrame(
                    transferId = transferIdHex,
                    totalLengthBytes = payloadBytes.size,
                    expectedHashHex = shaHex,
                    frameIndex = idx,
                    minRequiredFrames = encoder.blockCount,
                    payloadBytes = droplet.encodeBytes(),
                )
            }
        }

        /**
         * Creates a [FountainDecoderBridge] backed by Person A's real [LtFountainDecoder] with
         * belief-propagation peeling and SHA-256 verification.
         */
        public fun coreFountainDecoderBridge(crypto: CryptoBackend): FountainDecoderBridge =
            FountainDecoderBridge { expectedLengthBytes, expectedHashHex, frames ->
                val decoder = LtFountainDecoder(crypto)
                var reconstructed: ByteArray? = null
                for (qrFrame in frames) {
                    val decoded =
                        runCatching { FountainFrame.decodeBytes(qrFrame.payloadBytes) }
                            .mapCatching { droplet -> decoder.addFrame(droplet) }
                            .getOrNull()
                    if (decoded != null) {
                        reconstructed = decoded
                        break
                    }
                }
                reconstructed?.takeIf {
                    it.size == expectedLengthBytes &&
                        com.omnimesh.core.store.Bytes
                            .copyOf(crypto.sha256(it))
                            .toHexLower() == expectedHashHex
                }
            }
    }
}
