package com.omnimesh.core.envelope

import net.jpountz.lz4.LZ4Exception
import net.jpountz.lz4.LZ4Factory
import java.nio.ByteBuffer
import java.nio.ByteOrder

public data class PackedPlaintextContainer(
    val codecId: Int,
    val dataLen: Int,
    val bucketSize: Int,
    val containerBytes: ByteArray,
)

public data class UnpackedPlaintextContainer(
    val codecId: Int,
    val protoBytes: ByteArray,
)

/**
 * Conditional raw LZ4 block compression + discrete size-bucket padding container.
 *
 * Security mandate (`docs/protocol-spec.md` Section 5.3 & CVE-2025-12183 mitigation):
 * Uses `at.yawk.lz4:lz4-java` strictly via `LZ4Factory.safeInstance().safeDecompressor()`,
 * NEVER calling `fastDecompressor()` or `sun.misc.Unsafe` paths on untrusted input.
 */
public object PlaintextContainerCodec {
    private val safeFactory: LZ4Factory = LZ4Factory.safeInstance()
    private val safeCompressor = safeFactory.fastCompressor()
    private val safeDecompressor = safeFactory.safeDecompressor()

    public fun pack(protoBytes: ByteArray): PackedPlaintextContainer {
        if (protoBytes.isEmpty() || protoBytes.size > ProtocolConstants.MAX_UNCOMPRESSED_BYTES) {
            throw ProtocolException(ProtocolError.PAYLOAD_TOO_LARGE)
        }

        val maxCompressed = safeCompressor.maxCompressedLength(protoBytes.size)
        val compressedBuf = ByteArray(maxCompressed)
        val compressedLen = safeCompressor.compress(protoBytes, 0, protoBytes.size, compressedBuf, 0, maxCompressed)

        val codecId: Int
        val payloadData: ByteArray
        if (compressedLen < protoBytes.size) {
            codecId = ProtocolConstants.CODEC_LZ4_BLOCK
            payloadData = compressedBuf.copyOfRange(0, compressedLen)
        } else {
            codecId = ProtocolConstants.CODEC_NONE
            payloadData = protoBytes
        }

        val bucketSize =
            ProtocolConstants.PADDING_BUCKETS.firstOrNull { 5 + payloadData.size <= it }
                ?: throw ProtocolException(ProtocolError.PAYLOAD_TOO_LARGE)

        val container = ByteArray(bucketSize) // zero-initialized for deterministic zero padding
        val buf = ByteBuffer.wrap(container).order(ByteOrder.BIG_ENDIAN)
        buf.put(codecId.toByte())
        buf.putShort(payloadData.size.toShort())
        buf.putShort(protoBytes.size.toShort())
        buf.put(payloadData)

        return PackedPlaintextContainer(
            codecId = codecId,
            dataLen = payloadData.size,
            bucketSize = bucketSize,
            containerBytes = container,
        )
    }

    public fun unpack(containerBytes: ByteArray): UnpackedPlaintextContainer {
        requireProto(containerBytes.size in ProtocolConstants.PADDING_BUCKETS, ProtocolError.INVALID_PADDING_BUCKET)
        val buf = ByteBuffer.wrap(containerBytes).order(ByteOrder.BIG_ENDIAN)
        val codecId = buf.get().toInt() and 0xFF
        val dataLen = buf.getShort().toInt() and 0xFFFF
        val uncompressedLen = buf.getShort().toInt() and 0xFFFF

        requireProto(dataLen >= 1, ProtocolError.INVALID_CONTAINER_LEN)
        requireProto(5 + dataLen <= containerBytes.size, ProtocolError.INVALID_CONTAINER_LEN)
        requireProto(
            uncompressedLen in 1..ProtocolConstants.MAX_UNCOMPRESSED_BYTES,
            ProtocolError.INVALID_UNCOMPRESSED_LEN,
        )
        val hasOnlyZeroPadding = (5 + dataLen until containerBytes.size).all { containerBytes[it] == 0.toByte() }
        requireProto(hasOnlyZeroPadding, ProtocolError.NONZERO_PADDING)

        val data = containerBytes.copyOfRange(5, 5 + dataLen)
        return when (codecId) {
            ProtocolConstants.CODEC_NONE -> {
                requireProto(dataLen == uncompressedLen, ProtocolError.RAW_LENGTH_MISMATCH)
                UnpackedPlaintextContainer(codecId = codecId, protoBytes = data)
            }

            ProtocolConstants.CODEC_LZ4_BLOCK -> {
                val decoded = decompressLz4(data = data, dataLen = dataLen, uncompressedLen = uncompressedLen)
                UnpackedPlaintextContainer(codecId = codecId, protoBytes = decoded)
            }

            else -> throw ProtocolException(ProtocolError.UNSUPPORTED_CODEC)
        }
    }

    private fun decompressLz4(
        data: ByteArray,
        dataLen: Int,
        uncompressedLen: Int,
    ): ByteArray {
        requireProto(dataLen < uncompressedLen, ProtocolError.LZ4_NOT_SMALLER)
        val maxAllowedOut =
            minOf(
                ProtocolConstants.MAX_UNCOMPRESSED_BYTES,
                dataLen * ProtocolConstants.MAX_LZ4_RATIO,
            )
        requireProto(uncompressedLen <= maxAllowedOut, ProtocolError.LZ4_RATIO_EXCEEDED)

        val decoded = ByteArray(uncompressedLen)
        val produced =
            try {
                safeDecompressor.decompress(data, 0, dataLen, decoded, 0, uncompressedLen)
            } catch (e: LZ4Exception) {
                throw ProtocolException(ProtocolError.LZ4_DECOMPRESS_FAILED, e.message ?: "LZ4 error", e)
            }
        requireProto(produced == uncompressedLen, ProtocolError.LZ4_DECOMPRESS_FAILED)
        return decoded
    }
}
