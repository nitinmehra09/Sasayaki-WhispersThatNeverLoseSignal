package com.omnimesh.transport.ble

import org.junit.Assert.assertEquals
import org.junit.Test

class BleMeshTransportModuleTest {
    @Test
    fun `ble transport module id matches specification`() {
        assertEquals("ble", BleMeshTransportModule.TRANSPORT_ID)
    }
}
