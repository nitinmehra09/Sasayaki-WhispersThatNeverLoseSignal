package com.omnimesh.transport.lora

import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Meshtastic Phone API Protobuf + USB-OTG Streaming Wire Codec (`Phase 5`).
 *
 * Implements the documented Meshtastic BLE/USB protobuf framing for `PRIVATE_APP (portnum = 256)`
 * opaque encrypted payloads without pulling in a full protobuf runtime:
 * - `ToRadio { packet (field 1, len-delimited): MeshPacket }`
 * - `FromRadio { packet (field 2, len-delimited): MeshPacket }`
 * - `MeshPacket { to (field 2, fixed32), decoded (field 4, len-delimited): Data, hop_limit (field 9, varint) }`
 * - `Data { portnum (field 1, varint = 256 PRIVATE_APP), payload (field 2, bytes) }`
 * - USB-OTG serial streaming header: `0x94 0xC3 <len_hi> <len_lo> <protobuf_bytes>`
 */
public object MeshtasticProtobufCodec {
    public val MESHTASTIC_SERVICE_UUID: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
    public val TORADIO_CHAR_UUID: UUID = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
    public val FROMRADIO_CHAR_UUID: UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
    public val FROMNUM_CHAR_UUID: UUID = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")

    public const val PORTNUM_PRIVATE_APP: Int = 256
    public const val BROADCAST_NODE_NUM: Int = 0xFFFFFFFF.toInt()
    public const val USB_MAGIC_0: Byte = 0x94.toByte()
    public const val USB_MAGIC_1: Byte = 0xC3.toByte()
    public const val MAX_PROTOBUF_FRAME_BYTES: Int = 512

    public fun encodeToRadioPrivateApp(
        encryptedPayload: ByteArray,
        hopLimit: Int = MeshtasticBridgeAdapter.RECOMMENDED_MAX_HOPS,
    ): ByteArray {
        require(encryptedPayload.size in 1..MeshtasticBridgeAdapter.MAX_LORA_PACKET_BYTES) {
            "Meshtastic private-app payload must be 1..${MeshtasticBridgeAdapter.MAX_LORA_PACKET_BYTES} bytes"
        }
        val dataMsg =
            ByteArrayOutputStream()
                .apply {
                    writeTag(fieldNumber = 1, wireType = 0)
                    writeVarint(PORTNUM_PRIVATE_APP.toLong())
                    writeTag(fieldNumber = 2, wireType = 2)
                    writeBytesField(encryptedPayload)
                }.toByteArray()
        val meshPacket =
            ByteArrayOutputStream()
                .apply {
                    writeTag(fieldNumber = 2, wireType = 5)
                    writeFixed32Le(BROADCAST_NODE_NUM)
                    writeTag(fieldNumber = 4, wireType = 2)
                    writeBytesField(dataMsg)
                    writeTag(fieldNumber = 9, wireType = 0)
                    writeVarint(hopLimit.coerceIn(1, 3).toLong())
                }.toByteArray()
        return ByteArrayOutputStream()
            .apply {
                writeTag(fieldNumber = 1, wireType = 2)
                writeBytesField(meshPacket)
            }.toByteArray()
    }

    /**
     * Wraps a `ToRadio` protobuf message with Meshtastic's 4-byte USB-OTG serial header (`0x94 0xC3`).
     */
    public fun wrapUsbSerialFrame(protobufBytes: ByteArray): ByteArray {
        require(protobufBytes.size in 1..MAX_PROTOBUF_FRAME_BYTES) { "Invalid protobuf frame size" }
        val out = ByteArray(4 + protobufBytes.size)
        out[0] = USB_MAGIC_0
        out[1] = USB_MAGIC_1
        out[2] = ((protobufBytes.size ushr 8) and 0xFF).toByte()
        out[3] = (protobufBytes.size and 0xFF).toByte()
        protobufBytes.copyInto(out, destinationOffset = 4)
        return out
    }

    public fun unwrapUsbSerialFrame(serialBytes: ByteArray): ByteArray? {
        val validHeader =
            serialBytes.size >= 5 &&
                serialBytes[0] == USB_MAGIC_0 &&
                serialBytes[1] == USB_MAGIC_1
        return if (!validHeader) {
            null
        } else {
            val len = ((serialBytes[2].toInt() and 0xFF) shl 8) or (serialBytes[3].toInt() and 0xFF)
            if (len in 1..MAX_PROTOBUF_FRAME_BYTES && serialBytes.size >= 4 + len) {
                serialBytes.copyOfRange(4, 4 + len)
            } else {
                null
            }
        }
    }

    /**
     * Extracts the opaque `PRIVATE_APP (256)` payload from either a `FromRadio` (field 2)
     * or `ToRadio` (field 1) Meshtastic protobuf frame.
     */
    public fun decodePrivateAppPayload(protoBytes: ByteArray): ByteArray? =
        readLengthDelimitedField(protoBytes, targetFields = setOf(1, 2))
            ?.let { meshPacket -> readLengthDelimitedField(meshPacket, targetFields = setOf(4)) }
            ?.let { dataMsg ->
                val portNum = readVarintField(dataMsg, targetField = 1)
                if (portNum == PORTNUM_PRIVATE_APP.toLong()) {
                    readLengthDelimitedField(dataMsg, targetFields = setOf(2))
                } else {
                    null
                }
            }?.takeIf { it.size in 1..MeshtasticBridgeAdapter.MAX_LORA_PACKET_BYTES }

    private fun readLengthDelimitedField(
        bytes: ByteArray,
        targetFields: Set<Int>,
    ): ByteArray? {
        var pos = 0
        var found: ByteArray? = null
        while (pos in bytes.indices && found == null) {
            val tagPair = readVarint(bytes, pos)
            if (tagPair == null) {
                pos = bytes.size
            } else {
                val (tag, nextPos) = tagPair
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x07).toInt()
                pos = stepBytesField(bytes, wireType, fieldNum, nextPos, targetFields) { found = it }
            }
        }
        return found
    }

    private fun stepBytesField(
        bytes: ByteArray,
        wireType: Int,
        fieldNum: Int,
        nextPos: Int,
        targetFields: Set<Int>,
        onMatch: (ByteArray) -> Unit,
    ): Int =
        if (wireType == 2) {
            val lenPair = readVarint(bytes, nextPos)
            if (lenPair == null) {
                bytes.size
            } else {
                val end = lenPair.second + lenPair.first.toInt()
                if (end <= bytes.size && fieldNum in targetFields) {
                    onMatch(bytes.copyOfRange(lenPair.second, end))
                }
                end
            }
        } else {
            skipWireValue(bytes, wireType, nextPos)
        }

    private fun readVarintField(
        bytes: ByteArray,
        targetField: Int,
    ): Long? {
        var pos = 0
        var found: Long? = null
        while (pos in bytes.indices && found == null) {
            val tagPair = readVarint(bytes, pos)
            if (tagPair == null) {
                pos = bytes.size
            } else {
                val (tag, nextPos) = tagPair
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x07).toInt()
                pos = stepVarintField(bytes, wireType, fieldNum, nextPos, targetField) { found = it }
            }
        }
        return found
    }

    private fun stepVarintField(
        bytes: ByteArray,
        wireType: Int,
        fieldNum: Int,
        nextPos: Int,
        targetField: Int,
        onMatch: (Long) -> Unit,
    ): Int =
        if (wireType == 0) {
            val valPair = readVarint(bytes, nextPos)
            if (valPair == null) {
                bytes.size
            } else {
                if (fieldNum == targetField) onMatch(valPair.first)
                valPair.second
            }
        } else {
            skipWireValue(bytes, wireType, nextPos)
        }

    private fun skipWireValue(
        bytes: ByteArray,
        wireType: Int,
        nextPos: Int,
    ): Int =
        when (wireType) {
            0 -> readVarint(bytes, nextPos)?.second ?: bytes.size
            1 -> nextPos + 8
            5 -> nextPos + 4
            2 -> readVarint(bytes, nextPos)?.let { (len, bodyStart) -> bodyStart + len.toInt() } ?: bytes.size
            else -> bytes.size
        }

    private fun readVarint(
        bytes: ByteArray,
        start: Int,
    ): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < bytes.size && shift < 64) {
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return result to pos
            }
            shift += 7
        }
        return null
    }

    private fun ByteArrayOutputStream.writeTag(
        fieldNumber: Int,
        wireType: Int,
    ) {
        writeVarint(((fieldNumber shl 3) or wireType).toLong())
    }

    private fun ByteArrayOutputStream.writeVarint(value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        write((v and 0x7FL).toInt())
    }

    private fun ByteArrayOutputStream.writeBytesField(data: ByteArray) {
        writeVarint(data.size.toLong())
        write(data)
    }

    private fun ByteArrayOutputStream.writeFixed32Le(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 24) and 0xFF)
    }
}
