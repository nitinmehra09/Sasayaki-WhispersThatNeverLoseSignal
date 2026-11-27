package com.omnimesh.app

import com.omnimesh.app.network.ConnectivityProfileMode
import com.omnimesh.app.network.SatelliteLinkPolicy
import com.omnimesh.app.network.SatelliteProfileController
import com.omnimesh.app.service.BatteryDutyCyclePolicy
import com.omnimesh.app.service.DutyCycleTier
import com.omnimesh.core.service.InternetMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SatelliteAndBatteryPolicyTest {
    @Test
    fun `satellite slow-link disables bridging and large transfers and honors global internet opt-in`() {
        val controller = SatelliteProfileController()

        // Internet OFF -> zero internet transmission permitted even if satellite active
        val offPolicy =
            controller.evaluate(
                internetMode = InternetMode.OFF,
                profileMode = ConnectivityProfileMode.FORCE_SATELLITE_SLOW_LINK,
                osDetectedSatellite = true,
            )
        assertTrue(offPolicy.isSlowLinkActive)
        assertFalse(offPolicy.internetTransmissionPermitted)
        assertFalse(offPolicy.bridgeAllowed)
        assertFalse(offPolicy.largeTransfersAllowed)
        assertEquals(SatelliteLinkPolicy.SATELLITE_TINY_MESSAGE_BYTES, offPolicy.maxMessageBytes)
        assertEquals(SatelliteLinkPolicy.SATELLITE_EXTENDED_TIMEOUT_MS, offPolicy.requestTimeoutMs)

        // Bridge mode on satellite still disables bridging!
        val bridgeOnSat =
            controller.evaluate(
                internetMode = InternetMode.BRIDGE,
                profileMode = ConnectivityProfileMode.AUTO_OS,
                osDetectedSatellite = true,
            )
        assertTrue(bridgeOnSat.internetTransmissionPermitted)
        assertFalse(bridgeOnSat.bridgeAllowed)
        assertFalse(bridgeOnSat.largeTransfersAllowed)

        // Standard link allows bridging when BRIDGE opted in
        val bridgeStandard =
            controller.evaluate(
                internetMode = InternetMode.BRIDGE,
                profileMode = ConnectivityProfileMode.FORCE_STANDARD,
                osDetectedSatellite = true,
            )
        assertFalse(bridgeStandard.isSlowLinkActive)
        assertTrue(bridgeStandard.bridgeAllowed)
        assertTrue(bridgeStandard.largeTransfersAllowed)
    }

    @Test
    fun `battery duty cycle pauses third-party bridging below 20 percent unplugged`() {
        val charging = BatteryDutyCyclePolicy.evaluate(batteryPercent = 15, isCharging = true)
        assertEquals(DutyCycleTier.PERFORMANCE, charging.tier)
        assertTrue(charging.allowThirdPartyBridging)

        val balanced = BatteryDutyCyclePolicy.evaluate(batteryPercent = 60, isCharging = false)
        assertEquals(DutyCycleTier.BALANCED, balanced.tier)
        assertTrue(balanced.allowThirdPartyBridging)

        val lowUnplugged = BatteryDutyCyclePolicy.evaluate(batteryPercent = 19, isCharging = false)
        assertEquals(DutyCycleTier.POWER_SAVER, lowUnplugged.tier)
        assertFalse(lowUnplugged.allowThirdPartyBridging)
        assertTrue(lowUnplugged.allowBackgroundRelay)

        val criticalUnplugged = BatteryDutyCyclePolicy.evaluate(batteryPercent = 8, isCharging = false)
        assertEquals(DutyCycleTier.CRITICAL_CONSERVE, criticalUnplugged.tier)
        assertFalse(criticalUnplugged.allowThirdPartyBridging)
        assertFalse(criticalUnplugged.allowBackgroundRelay)
    }
}
