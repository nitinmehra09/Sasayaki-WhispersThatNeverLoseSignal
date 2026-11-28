package com.omnimesh.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import com.omnimesh.app.nfc.AndroidNfcContactReader
import com.omnimesh.app.service.MeshForegroundService
import com.omnimesh.app.service.OmniMeshPermissions
import com.omnimesh.app.ui.OmniMeshApp
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.transport.nfc.NfcContactResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

/**
 * OmniMesh Android entry point (`B1.3` / `B1.4` + Phase 2 NFC contact tap).
 *
 * Initializes the real [AndroidOmniMeshService] container, prompts for required Bluetooth &
 * Notification runtime permissions on launch, starts [MeshForegroundService] + refreshes BLE
 * radio once granted, and connects Android NFC foreground tag reading directly to the
 * contact import flow (keeping static QR as universal fallback).
 */
public class MainActivity : ComponentActivity() {
    private val missingMeshPermissionsState = mutableStateOf(false)
    private val externalAlerts = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private val meshPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            syncMeshPermissionsAndRadio()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val activeService = OmniMeshServiceLocator.initializeRealRuntime(applicationContext)
        syncMeshPermissionsAndRadio()
        requestMissingMeshPermissions()
        AndroidNfcContactReader.parseNdefFromIntent(intent)?.let(::handleNfcContactResult)
        setContent {
            OmniMeshApp(
                service = activeService,
                fakeService = OmniMeshServiceLocator.fakeServiceOrNull,
                missingMeshPermissions = missingMeshPermissionsState.value,
                onRequestMeshPermissions = ::requestMissingMeshPermissions,
                externalAlerts = externalAlerts,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        syncMeshPermissionsAndRadio()
        AndroidNfcContactReader.enableForegroundTagReading(this, ::handleNfcContactResult)
    }

    override fun onPause() {
        AndroidNfcContactReader.disableForegroundTagReading(this)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AndroidNfcContactReader.parseNdefFromIntent(intent)?.let(::handleNfcContactResult)
    }

    private fun handleNfcContactResult(result: NfcContactResult) {
        when (result) {
            is NfcContactResult.Rejected -> {
                externalAlerts.tryEmit("NFC: ${result.reason}")
            }
            is NfcContactResult.ContactCardUri -> {
                lifecycleScope.launch {
                    val service = OmniMeshServiceLocator.service
                    when (val imported = service.importContactCard(result.uri)) {
                        is ServiceResult.Success ->
                            externalAlerts.tryEmit("NFC contact imported: ${imported.value.displayName}")
                        is ServiceResult.Failure ->
                            externalAlerts.tryEmit("NFC import rejected: ${imported.error}")
                    }
                }
            }
        }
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
