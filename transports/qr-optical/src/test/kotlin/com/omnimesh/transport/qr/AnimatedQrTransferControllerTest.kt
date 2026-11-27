package com.omnimesh.transport.qr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimatedQrTransferControllerTest {
    @Test
    fun `reconstructs transfer with missed frames duplicates and pause resume`() {
        val expectedBytes = ByteArray(2_048) { (it % 251).toByte() }
        val decoder =
            FountainDecoderBridge { expectedLen, _, frames ->
                if (frames.size >= 4 && expectedLen == expectedBytes.size) expectedBytes else null
            }
        val controller = AnimatedQrTransferController(decoder)

        val frames =
            (0..6).map { index ->
                AnimatedQrFrame(
                    transferId = "tx-2kb",
                    totalLengthBytes = 2_048,
                    expectedHashHex = "abcd1234",
                    frameIndex = index,
                    minRequiredFrames = 4,
                    payloadBytes = ByteArray(400) { (index + it).toByte() },
                ).encodeToQrText()
            }

        // Deliberately drop frames 1 and 3; feed duplicates and pause/resume mid-stream
        assertNull(controller.onScannedQrText(frames[0]))
        assertNull(controller.onScannedQrText(frames[0])) // duplicate ignored
        assertEquals(1, controller.progress.value.receivedUniqueFrames)

        controller.pause()
        assertTrue(controller.progress.value.isPaused)
        assertNull(controller.onScannedQrText(frames[2])) // ignored while paused
        assertEquals(1, controller.progress.value.receivedUniqueFrames)

        controller.resume()
        assertFalse(controller.progress.value.isPaused)
        assertNull(controller.onScannedQrText(frames[2]))
        assertNull(controller.onScannedQrText(frames[4]))
        val reconstructed = controller.onScannedQrText(frames[6])
        assertArrayEquals(expectedBytes, reconstructed)
        assertTrue(controller.progress.value.isComplete)
        assertEquals(1f, controller.progress.value.progressFraction, 0.001f)
    }
}
