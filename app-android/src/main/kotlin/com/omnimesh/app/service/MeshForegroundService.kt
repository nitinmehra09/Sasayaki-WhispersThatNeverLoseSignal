package com.omnimesh.app.service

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
import com.omnimesh.app.OmniMeshServiceLocator
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.MeshStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Connected-device foreground service (`B1.3`).
 *
 * Maintains the persistent mode notification ("Mesh running" offline vs. red-styled
 * "Internet mode ON" with one-tap "Turn off" action) without ever placing message text,
 * sender names, or fingerprints into the notification (`T-21`).
 */
public class MeshForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        OmniMeshServiceLocator.initializeRealRuntime(applicationContext)
        ensureNotificationChannel(this)
        observeServiceState()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int =
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                START_NOT_STICKY
            }
            ACTION_DISABLE_INTERNET -> {
                serviceScope.launch {
                    OmniMeshServiceLocator.service.disableInternetImmediately()
                }
                START_STICKY
            }
            else -> startConnectedDeviceForeground()
        }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun observeServiceState() {
        val service = OmniMeshServiceLocator.service
        serviceScope.launch {
            combine(service.internetConsent, service.meshStatus) { consent, status -> consent to status }
                .collect { (consent, status) ->
                    val manager = getSystemService(NotificationManager::class.java)
                    manager.notify(
                        NOTIFICATION_ID,
                        buildStatusNotification(this@MeshForegroundService, consent, status),
                    )
                }
        }
        serviceScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(MAINTENANCE_TICK_MS)
                OmniMeshServiceLocator.androidServiceOrNull?.processDueQueueAndTimers()
            }
        }
    }

    private fun startConnectedDeviceForeground(): Int {
        val service = OmniMeshServiceLocator.service
        val notification = buildStatusNotification(this, service.internetConsent.value, service.meshStatus.value)
        val serviceType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            serviceScope.launch { service.start() }
            START_STICKY
        } catch (_: SecurityException) {
            stopSelf()
            START_NOT_STICKY
        }
    }

    public companion object {
        public const val CHANNEL_ID: String = "omnimesh_mesh_status"
        public const val NOTIFICATION_ID: Int = 2001
        public const val ACTION_START: String = "com.omnimesh.app.service.ACTION_START"
        public const val ACTION_STOP: String = "com.omnimesh.app.service.ACTION_STOP"
        public const val ACTION_DISABLE_INTERNET: String = "com.omnimesh.app.service.ACTION_DISABLE_INTERNET"
        private const val MAINTENANCE_TICK_MS: Long = 30_000L
        private const val INTERNET_ALERT_RED_ARGB: Int = 0xFFB91C1C.toInt()

        public fun start(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        public fun stop(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        public fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel =
                    NotificationChannel(
                        CHANNEL_ID,
                        "OmniMesh Status",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Shows whether OmniMesh is offline or in Internet Mode."
                        setShowBadge(false)
                    }
                manager.createNotificationChannel(channel)
            }
        }

        /**
         * Builds the persistent notification matching `ui-context.md` and `threat-model.md` `T-21`.
         * Strictly excludes message previews, sender names, and key fingerprints.
         */
        public fun buildStatusNotification(
            context: Context,
            consent: InternetConsentState,
            meshStatus: MeshStatus,
        ): Notification {
            val openAppIntent =
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            val builder =
                NotificationCompat
                    .Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentIntent(openAppIntent)

            if (consent.isInternetActive) {
                val disableIntent =
                    PendingIntent.getService(
                        context,
                        1,
                        Intent(context, MeshForegroundService::class.java).apply {
                            action = ACTION_DISABLE_INTERNET
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                val body =
                    if (consent.isBridging) {
                        "Messages may travel over the internet • BRIDGING for others"
                    } else {
                        "Messages may travel over the internet"
                    }
                builder
                    .setContentTitle("Internet mode ON")
                    .setContentText(body)
                    .setColor(INTERNET_ALERT_RED_ARGB)
                    .setColorized(true)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Turn off", disableIntent)
            } else {
                builder
                    .setContentTitle("Mesh running")
                    .setContentText("Bluetooth mesh: ${meshStatus.blePeerCount} peers")
            }

            return builder.build()
        }
    }
}
