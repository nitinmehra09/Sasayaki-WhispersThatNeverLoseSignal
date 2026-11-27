package com.omnimesh.app

import android.Manifest
import com.omnimesh.app.spike.BleSpikeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleSpikeConfigTest {
    @Test
    fun `api 26 through 30 request fine location for ble scanning`() {
        listOf(26, 28, 30).forEach { api ->
            val perms = BleSpikeConfig.requiredPermissionsForApi(api)
            assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), perms)
        }
    }

    @Test
    fun `api 31 and 32 request bluetooth scan advertise connect without location or notifications`() {
        listOf(31, 32).forEach { api ->
            val perms = BleSpikeConfig.requiredPermissionsForApi(api)
            assertTrue(perms.contains(Manifest.permission.BLUETOOTH_SCAN))
            assertTrue(perms.contains(Manifest.permission.BLUETOOTH_ADVERTISE))
            assertTrue(perms.contains(Manifest.permission.BLUETOOTH_CONNECT))
            assertFalse(perms.contains(Manifest.permission.ACCESS_FINE_LOCATION))
            assertFalse(perms.contains(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    @Test
    fun `api 33 and newer add post notifications permission`() {
        listOf(33, 34, 35, 36).forEach { api ->
            val perms = BleSpikeConfig.requiredPermissionsForApi(api)
            assertTrue(perms.contains(Manifest.permission.BLUETOOTH_SCAN))
            assertTrue(perms.contains(Manifest.permission.BLUETOOTH_ADVERTISE))
            assertTrue(perms.contains(Manifest.permission.BLUETOOTH_CONNECT))
            assertTrue(perms.contains(Manifest.permission.POST_NOTIFICATIONS))
            assertFalse(perms.contains(Manifest.permission.ACCESS_FINE_LOCATION))
        }
    }

    @Test
    fun `raw spike test frames encode and decode sequence across all target sizes`() {
        BleSpikeConfig.TEST_PAYLOAD_SIZES.forEachIndexed { index, size ->
            val sequence = index + 42
            val frame = BleSpikeConfig.buildTestFrame(sequence = sequence, payloadSizeBytes = size)
            assertEquals(size, frame.size)
            assertEquals(sequence, BleSpikeConfig.parseTestFrameSequence(frame))
        }
    }

    @Test
    fun `corrupted or short frames return null sequence`() {
        assertNull(BleSpikeConfig.parseTestFrameSequence(byteArrayOf(1, 2, 3)))
        assertNull(BleSpikeConfig.parseTestFrameSequence(ByteArray(64) { 0 }))
    }
}
