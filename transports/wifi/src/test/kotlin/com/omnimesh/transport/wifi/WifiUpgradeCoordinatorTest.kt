package com.omnimesh.transport.wifi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omnimesh.core.service.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WifiUpgradeCoordinatorTest {
    @Test
    fun `resumable chunk bitmap tracks missing chunks and completes cleanly`() {
        val manifest = ResumableTransferManifest("img-1", 40_000L, 10_000, 4, "aabbcc")
        val coordinator = WifiUpgradeCoordinator()

        coordinator.beginUpgrade("peer-ble-1", manifest, previouslyReceivedChunks = setOf(0, 2))
        assertEquals(listOf(1, 3), coordinator.state.value.missingChunkIndices())
        assertEquals(0.5f, coordinator.state.value.progressFraction, 0.001f)

        coordinator.onWifiLinkConnected()
        assertEquals(WifiUpgradeStage.CONNECTED, coordinator.state.value.stage)

        coordinator.recordChunkReceived(1)
        assertEquals(WifiUpgradeStage.TRANSFERRING, coordinator.state.value.stage)
        coordinator.recordChunkReceived(3)
        assertEquals(WifiUpgradeStage.COMPLETED, coordinator.state.value.stage)
        assertTrue(
            coordinator.state.value
                .missingChunkIndices()
                .isEmpty(),
        )
    }

    @Test
    fun `large transfer policy blocks BLE and satellite and downscales large images`() {
        assertTrue(WifiUpgradeCoordinator.isLargeTransferAllowed(TransportKind.WIFI, internetOptedIn = false))
        assertFalse(WifiUpgradeCoordinator.isLargeTransferAllowed(TransportKind.BLE, internetOptedIn = true))
        assertFalse(
            WifiUpgradeCoordinator.isLargeTransferAllowed(TransportKind.INTERNET_NOSTR, internetOptedIn = false),
        )
        assertTrue(WifiUpgradeCoordinator.isLargeTransferAllowed(TransportKind.INTERNET_NOSTR, internetOptedIn = true))
        assertFalse(
            WifiUpgradeCoordinator.isLargeTransferAllowed(
                TransportKind.INTERNET_NOSTR,
                internetOptedIn = true,
                isSlowSatelliteProfile = true,
            ),
        )

        val resized = WifiUpgradeCoordinator.computeDownscaledDimensions(4_000, 3_000, maxEdgePx = 1_600)
        assertEquals(ImageDimensions(1_600, 1_200), resized)

        val context = ApplicationProvider.getApplicationContext<Context>()
        WifiUpgradeCoordinator.inspectCapabilities(context)
    }
}
