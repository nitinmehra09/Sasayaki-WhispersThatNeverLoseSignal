package com.omnimesh.app.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Version-scoped Android runtime permission helper (`B1.3`).
 * Keeps Android 8–11 (`ACCESS_FINE_LOCATION`), Android 12–12L (`BLUETOOTH_*`),
 * and Android 13–16 (`+ POST_NOTIFICATIONS`) rules centralized and unit-testable.
 */
public object OmniMeshPermissions {
    public fun requiredMeshPermissions(apiLevel: Int): List<String> {
        val permissions = mutableListOf<String>()
        if (apiLevel >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_ADVERTISE
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (apiLevel >= Build.VERSION_CODES.TIRAMISU) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        return permissions
    }

    public fun missingMeshPermissions(
        context: Context,
        apiLevel: Int = Build.VERSION.SDK_INT,
    ): List<String> =
        requiredMeshPermissions(apiLevel).filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }

    public fun hasConnectedDeviceServicePermissions(
        context: Context,
        apiLevel: Int = Build.VERSION.SDK_INT,
    ): Boolean =
        if (apiLevel >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            ).any { permission ->
                ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            }
        } else {
            true
        }
}
