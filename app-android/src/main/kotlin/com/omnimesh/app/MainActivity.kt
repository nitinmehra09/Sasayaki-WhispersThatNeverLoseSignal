package com.omnimesh.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.omnimesh.app.service.MeshForegroundService
import com.omnimesh.app.service.OmniMeshPermissions
import com.omnimesh.app.ui.OmniMeshApp

/**
 * OmniMesh Android entry point (`B1.3` / `B1.4`).
 *
 * Initializes the real [AndroidOmniMeshService] container (Person A's core/Room/Keystore/Nostr
 * wired to Person B's BLE adapter & UI) and launches [MeshForegroundService] once mesh permissions
 * are granted.
 */
public class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val activeService = OmniMeshServiceLocator.initializeRealRuntime(applicationContext)
        if (OmniMeshPermissions.missingMeshPermissions(this).isEmpty()) {
            runCatching { MeshForegroundService.start(this) }
        }
        setContent {
            OmniMeshApp(
                service = activeService,
                fakeService = OmniMeshServiceLocator.fakeServiceOrNull,
            )
        }
    }
}
