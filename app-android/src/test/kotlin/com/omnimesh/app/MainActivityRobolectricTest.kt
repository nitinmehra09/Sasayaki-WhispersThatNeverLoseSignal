package com.omnimesh.app

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MainActivityRobolectricTest {
    @Test
    fun `application manifest disables android backups`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val flags = context.applicationInfo.flags
        val allowBackupEnabled = (flags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0

        assertEquals("com.omnimesh.app", context.packageName)
        assertTrue("Expected android:allowBackup=false in manifest", !allowBackupEnabled)
    }
}
