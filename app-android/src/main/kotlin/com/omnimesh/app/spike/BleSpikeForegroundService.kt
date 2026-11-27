package com.omnimesh.app.spike

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.omnimesh.app.MainActivity

/**
 * Minimal `connectedDevice` foreground service used during the Phase 0 BLE Feasibility Spike
 * (`B0.1`) to measure screen-off scanning, advertising, and OEM battery behavior.
 */
public class BleSpikeForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int =
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            START_NOT_STICKY
        } else {
            startForegroundSafely()
        }

    private fun startForegroundSafely(): Int {
        ensureNotificationChannel()
        val notification = buildNotification()
        val serviceType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }

        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            START_STICKY
        } catch (_: SecurityException) {
            // Android 14+ throws SecurityException if connected-device permissions are missing.
            stopSelf()
            START_NOT_STICKY
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                    "OmniMesh BLE Spike",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Persistent notification for Phase 0 BLE feasibility testing."
                    setShowBadge(false)
                }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val stopIntent =
            PendingIntent.getService(
                this,
                1,
                Intent(this, BleSpikeForegroundService::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        return NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Mesh spike running")
            .setContentText("Phase 0 BLE connected-device feasibility probe active")
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    public companion object {
        private const val CHANNEL_ID: String = "omnimesh_ble_spike"
        private const val NOTIFICATION_ID: Int = 1001
        public const val ACTION_START: String = "com.omnimesh.app.spike.ACTION_START"
        public const val ACTION_STOP: String = "com.omnimesh.app.spike.ACTION_STOP"

        public fun start(context: Context) {
            val intent =
                Intent(context, BleSpikeForegroundService::class.java).apply {
                    action = ACTION_START
                }
            context.startForegroundService(intent)
        }

        public fun stop(context: Context) {
            val intent =
                Intent(context, BleSpikeForegroundService::class.java).apply {
                    action = ACTION_STOP
                }
            context.startService(intent)
        }
    }
}
