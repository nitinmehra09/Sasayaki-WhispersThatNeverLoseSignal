package com.omnimesh.transport.ble

import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BleLinkFrameCodecTest {
    @Test
    fun `segment and reassemble preserves opaque bytes across all BLE MTUs`() =
        runTest {
            val mtus = listOf(23, 64, 185, 247, 517)
            checkAll(
                Arb.byteArray(Arb.int(1..BleMeshTransportModule.DEFAULT_MAX_PAYLOAD_BYTES), Arb.byte()),
                Arb.element(mtus),
                Arb.int(1..60_000),
            ) { payload, mtu, frameId ->
                val chunks = BleLinkFrameCodec.segment(frameId, payload, mtu)
                val maxChunkLen = BleLinkFrameCodec.maxGattPayloadBytes(mtu)
                chunks.forEach { chunk ->
                    assert(chunk.size <= maxChunkLen) { "Chunk ${chunk.size} exceeded max $maxChunkLen for MTU $mtu" }
                }

                val reassembler = BleLinkReassembler()
                var output: ByteArray? = null
                chunks.reversed().forEach { chunk ->
                    val candidate = reassembler.acceptChunk("peer-a", chunk, nowMonotonicMs = 1_000L)
                    if (candidate != null) {
                        output = candidate
                    }
                }
                assertArrayEquals(payload, output)
            }
        }

    @Test
    fun `conflicting chunk content or expired link assemblies are dropped safely`() {
        val original = ByteArray(232) { it.toByte() }
        val chunks = BleLinkFrameCodec.segment(linkFrameId = 7, wireFrame = original, negotiatedMtu = 100)
        assert(chunks.size >= 3)

        val reassembler = BleLinkReassembler(assemblyTimeoutMs = 5_000L)
        assertNull(reassembler.acceptChunk("peer-a", chunks[0], nowMonotonicMs = 1_000L))

        val tamperedFirst = chunks[0].copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertNull(reassembler.acceptChunk("peer-a", tamperedFirst, nowMonotonicMs = 1_500L))

        // Timed-out partial assembly does not complete after expiry
        assertNull(reassembler.acceptChunk("peer-b", chunks[0], nowMonotonicMs = 1_000L))
        assertNull(reassembler.acceptChunk("peer-b", chunks[1], nowMonotonicMs = 7_500L))
        assertNull(reassembler.acceptChunk("peer-b", chunks[2], nowMonotonicMs = 7_600L))
    }

    @Test
    fun `ephemeral advertising id rotates after interval`() {
        var counter = 1
        val registry =
            BleEphemeralPeerRegistry(
                rotationIntervalMs = 180_000L,
                randomBytesProvider = { len -> ByteArray(len) { (counter++).toByte() } },
            )
        val first = registry.currentAdvertisingId(nowMonotonicMs = 0L)
        val stillFirst = registry.currentAdvertisingId(nowMonotonicMs = 179_999L)
        val rotated = registry.currentAdvertisingId(nowMonotonicMs = 180_000L)

        assertArrayEquals(first, stillFirst)
        assertEquals(8, rotated.size)
        assert(!first.contentEquals(rotated))
    }
}
