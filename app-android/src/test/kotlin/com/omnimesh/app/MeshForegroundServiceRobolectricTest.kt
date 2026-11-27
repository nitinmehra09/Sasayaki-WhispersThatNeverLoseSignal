package com.omnimesh.app

import android.Manifest
import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omnimesh.app.service.MeshForegroundService
import com.omnimesh.app.service.OmniMeshPermissions
import com.omnimesh.app.ui.qr.StaticQrGenerator
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MeshStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MeshForegroundServiceRobolectricTest {
    @Test
    fun `offline and internet mode notifications match ui-context and hide private content`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val offlineNotification =
            MeshForegroundService.buildStatusNotification(
                context = context,
                consent = InternetConsentState(mode = InternetMode.OFF),
                meshStatus = MeshStatus(blePeerCount = 3),
            )
        assertEquals("Mesh running", offlineNotification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("Bluetooth mesh: 3 peers", offlineNotification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertNull(offlineNotification.actions)

        val internetNotification =
            MeshForegroundService.buildStatusNotification(
                context = context,
                consent = InternetConsentState(mode = InternetMode.OWN_MESSAGES),
                meshStatus = MeshStatus(blePeerCount = 1),
            )
        assertEquals("Internet mode ON", internetNotification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(1, internetNotification.actions?.size)
        assertEquals("Turn off", internetNotification.actions?.first()?.title)

        val bridgeNotification =
            MeshForegroundService.buildStatusNotification(
                context = context,
                consent = InternetConsentState(mode = InternetMode.BRIDGE),
                meshStatus = MeshStatus(blePeerCount = 4),
            )
        val bridgeText = bridgeNotification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(bridgeText.contains("BRIDGING for others"))
    }

    @Test
    fun `permission matrix aligns with Android 8 through 16 requirements`() {
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            OmniMeshPermissions.requiredMeshPermissions(30),
        )
        val api31 = OmniMeshPermissions.requiredMeshPermissions(31)
        assertTrue(api31.contains(Manifest.permission.BLUETOOTH_SCAN))
        assertFalse(api31.contains(Manifest.permission.POST_NOTIFICATIONS))

        val api36 = OmniMeshPermissions.requiredMeshPermissions(36)
        assertTrue(api36.contains(Manifest.permission.BLUETOOTH_SCAN))
        assertTrue(api36.contains(Manifest.permission.POST_NOTIFICATIONS))
    }

    @Test
    fun `static QR generator encodes contact card URIs cleanly`() {
        val bitmap = StaticQrGenerator.generateBitmap("omnimesh://c/v1/CAESBUFsaWNl", sizePx = 256)
        assertNotNull(bitmap)
        assertEquals(256, bitmap!!.width)
        assertEquals(256, bitmap.height)
    }
}
