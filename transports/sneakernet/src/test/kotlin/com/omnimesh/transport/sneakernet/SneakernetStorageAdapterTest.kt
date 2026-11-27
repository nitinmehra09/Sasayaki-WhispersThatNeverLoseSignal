package com.omnimesh.transport.sneakernet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class SneakernetStorageAdapterTest {
    @Test
    fun `valid omb bundle exports and imports cleanly`() {
        val sampleBundle = SneakernetStorageAdapter.OMB_MAGIC + "encrypted-envelopes-payload".encodeToByteArray()
        val out = ByteArrayOutputStream()

        val exportResult = SneakernetStorageAdapter.writeBundleStream(out, sampleBundle)
        assertTrue(exportResult is SneakernetIoResult.Success)

        val importResult = SneakernetStorageAdapter.readAndPreValidateBundle(ByteArrayInputStream(out.toByteArray()))
        assertTrue(importResult is SneakernetIoResult.Success)
        assertArrayEquals(sampleBundle, (importResult as SneakernetIoResult.Success).value)
    }

    @Test
    fun `invalid magic or oversized bundles are rejected before core parsing`() {
        val badMagic = "NOT_OMB_DATA".encodeToByteArray()
        assertTrue(
            SneakernetStorageAdapter.readAndPreValidateBundle(
                ByteArrayInputStream(badMagic),
            ) is SneakernetIoResult.Failure,
        )

        val oversized = SneakernetStorageAdapter.OMB_MAGIC + ByteArray(200) { 0x42 }
        val result = SneakernetStorageAdapter.readAndPreValidateBundle(ByteArrayInputStream(oversized), maxBytes = 64)
        assertTrue(result is SneakernetIoResult.Failure)
    }
}
