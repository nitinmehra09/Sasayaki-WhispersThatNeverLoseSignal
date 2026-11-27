package com.omnimesh.simulator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SimulatorModuleTest {
    @Test
    fun `simulator module skeleton builds`() {
        assertEquals("simulator", SimulatorModule.MODULE_NAME)
    }
}
