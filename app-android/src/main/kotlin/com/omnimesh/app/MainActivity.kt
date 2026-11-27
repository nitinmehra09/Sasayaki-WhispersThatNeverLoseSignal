package com.omnimesh.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import com.omnimesh.app.service.MeshForegroundService
import com.omnimesh.app.service.OmniMeshPermissions
import com.omnimesh.app.ui.OmniMeshApp

/**
 * OmniMesh Android entry point (`B1.3` / `B1.4`).
 *
 * Initializes the real [AndroidOmniMeshService] container (Person A's core/Room/Keystore/Nostr
 * wired to Person B's BLE adapter & UI), automatically prompts for required Bluetooth &
 * Notification runtime permissions on launch, and starts [MeshForegroundService] + refreshes
 * the BLE radio as soon as permissions are granted.
 */
public class MainActivity : ComponentActivity() {
    private val missingMeshPermissionsState = mutableStateOf(false)

    private val meshPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            syncMeshPermissionsAndRadio()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val activeService = OmniMeshServiceLocator.initializeRealRuntime(applicationContext)
        syncMeshPermissionsAndRadio()
        requestMissingMeshPermissions()
        setContent {
            OmniMeshApp(
                service = activeService,
                fakeService = OmniMeshServiceLocator.fakeServiceOrNull,
                missingMeshPermissions = missingMeshPermissionsState.value,
                onRequestMeshPermissions = ::requestMissingMeshPermissions,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        syncMeshPermissionsAndRadio()
    }

    private fun requestMissingMeshPermissions() {
        val missing = OmniMeshPermissions.missingMeshPermissions(this)
        if (missing.isNotEmpty()) {
            meshPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun syncMeshPermissionsAndRadio() {
        val missing = OmniMeshPermissions.missingMeshPermissions(this)
        missingMeshPermissionsState.value = missing.isNotEmpty()
        if (missing.isEmpty()) {
            runCatching { MeshForegroundService.start(this) }
            OmniMeshServiceLocator.androidServiceOrNull?.refreshBleRadioAsync()
        }
    }
}
