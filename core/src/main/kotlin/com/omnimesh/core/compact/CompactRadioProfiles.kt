package com.omnimesh.core.compact

import com.omnimesh.core.envelope.ProtocolConstants
import com.omnimesh.core.envelope.WireFrameCodec
import com.omnimesh.core.store.Bytes
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Phase 4 Experimental Ultrasonic Audio Tiny-Payload Codec (`docs/OmniMesh-Project-Doc.md` §10 Phase 4).
 *
 * Designed for ~50-byte close-range key fingerprints and short pings with 16-bit CRC-CCITT integrity.
 */
public enum class TinyAudioFrameType(
    public val code: Int,
) {
    PING(0x01),
    FINGERPRINT(0x02),
    SHORT_TEXT(0x03),
    ;

    public companion object {
        public fun fromCode(code: Int): TinyAudioFrameType =
            entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("Unknown tiny audio type: $code")
    }
}

public data class TinyAudioFrame(
    val type: TinyAudioFrameType,
    val shortMsgId: Bytes,
    val payload: Bytes,
) {
    init {
        require(shortMsgId.size == 4) { "shortMsgId must be 4 bytes" }
        require(payload.size in 1..MAX_PAYLOAD_BYTES) { "Tiny audio payload must be 1..$MAX_PAYLOAD_BYTES bytes" }
    }

    public companion object {
        public const val MAX_PAYLOAD_BYTES: Int = 48
        public const val MAX_FRAME_BYTES: Int = 57 // 1 magic + 1 type + 4 id + 1 len + 48 payload + 2 crc
    }
}

public object TinyAudioFrameCodec {
    private const val MAGIC: Byte = 0xA4.toByte()

    public fun encode(frame: TinyAudioFrame): ByteArray {
        val payloadBytes = frame.payload.toByteArray()
        val body =
            ByteBuffer
                .allocate(1 + 1 + 4 + 1 + payloadBytes.size)
                .order(ByteOrder.BIG_ENDIAN)
                .put(MAGIC)
                .put(frame.type.code.toByte())
                .put(frame.shortMsgId.toByteArray())
                .put(payloadBytes.size.toByte())
                .put(payloadBytes)
                .array()
        val crc = crc16Ccitt(body)
        return ByteBuffer
            .allocate(body.size + 2)
            .order(ByteOrder.BIG_ENDIAN)
            .put(body)
            .putShort(crc.toShort())
            .array()
    }

    public fun decode(raw: ByteArray): TinyAudioFrame {
        require(raw.size in 10..TinyAudioFrame.MAX_FRAME_BYTES) { "Invalid tiny audio frame size: ${raw.size}" }
        val body = raw.copyOfRange(0, raw.size - 2)
        val expectedCrc = ((raw[raw.size - 2].toInt() and 0xFF) shl 8) or (raw[raw.size - 1].toInt() and 0xFF)
        require(crc16Ccitt(body) == expectedCrc) { "Tiny audio CRC-16 mismatch" }
        require(body[0] == MAGIC) { "Invalid tiny audio magic" }
        val type = TinyAudioFrameType.fromCode(body[1].toInt() and 0xFF)
        val shortId = Bytes.copyOf(body.copyOfRange(2, 6))
        val len = body[6].toInt() and 0xFF
        require(len in 1..TinyAudioFrame.MAX_PAYLOAD_BYTES && body.size == 7 + len) { "Invalid tiny audio length" }
        val payload = Bytes.copyOf(body.copyOfRange(7, 7 + len))
        return TinyAudioFrame(type = type, shortMsgId = shortId, payload = payload)
    }

    public fun crc16Ccitt(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc =
                    if ((crc and 0x8000) != 0) {
                        ((crc shl 1) xor 0x1021) and 0xFFFF
                    } else {
                        (crc shl 1) and 0xFFFF
                    }
            }
        }
        return crc
    }
}

/**
 * Phase 5 LoRa / Meshtastic Narrow-Link Profile (`docs/OmniMesh-Project-Doc.md` §10 Phase 5).
 *
 * Enforces ~200-byte packet budgets, conservative hop limit (`maxHops = 3`), and regional airtime/duty-cycle limits.
 */
public enum class LoraRegionProfile(
    public val regionCode: String,
    public val frequencyBandMhz: String,
    public val maxDutyCyclePercent: Double,
    public val maxPacketBytes: Int,
) {
    IN_865(regionCode = "IN", frequencyBandMhz = "865-867 MHz", maxDutyCyclePercent = 1.0, maxPacketBytes = 200),
    EU_868(regionCode = "EU_868", frequencyBandMhz = "868 MHz", maxDutyCyclePercent = 1.0, maxPacketBytes = 200),
    US_915(regionCode = "US", frequencyBandMhz = "902-928 MHz", maxDutyCyclePercent = 10.0, maxPacketBytes = 200),
}

public object LoraNarrowLinkProfile {
    public const val LORA_MAX_FRAME_BYTES: Int = 200
    public const val LORA_FRAG_PAYLOAD_BYTES: Int = LORA_MAX_FRAME_BYTES - ProtocolConstants.V1_HEADER_LEN // 168 B
    public const val LORA_MAX_HOPS: Int = 3

    /**
     * Fragments an encrypted OmniMesh payload blob for 200-byte LoRa / Meshtastic packets with bounded 3-hop TTL.
     */
    public fun fragmentForLora(
        msgId: Bytes,
        msgType: Int,
        relayExpirySec: Long,
        encryptedBlob: ByteArray,
    ): List<ByteArray> =
        WireFrameCodec.fragmentEncryptedBlob(
            msgId = msgId,
            msgType = msgType,
            relayExpirySec = relayExpirySec,
            encryptedBlob = encryptedBlob,
            ttl = LORA_MAX_HOPS,
            fragPayloadSize = LORA_FRAG_PAYLOAD_BYTES,
        )

    /**
     * Clamps relayed TTL on a LoRa hop so LoRa never floods beyond [LORA_MAX_HOPS].
     */
    public fun clampTtlForLoraRelay(frame: ByteArray): ByteArray? =
        WireFrameCodec.decrementTtlForRelay(frame, maxRelayedTtl = LORA_MAX_HOPS - 1)

    /** Checks whether transmitting [airtimeMs] stays within [region]'s hourly duty-cycle budget. */
    public fun allowsAirtime(
        region: LoraRegionProfile,
        usedAirtimeInHourMs: Long,
        nextPacketAirtimeMs: Long,
    ): Boolean {
        val maxAirtimeMs = (3_600_000.0 * (region.maxDutyCyclePercent / 100.0)).toLong()
        return usedAirtimeInHourMs + nextPacketAirtimeMs <= maxAirtimeMs
    }
}
