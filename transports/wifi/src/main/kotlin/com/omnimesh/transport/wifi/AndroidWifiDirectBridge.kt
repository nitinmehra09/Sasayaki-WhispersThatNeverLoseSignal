package com.omnimesh.transport.wifi

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public data class WifiDirectPeer(
    val deviceName: String,
    val deviceAddress: String,
)

public data class WifiDirectStatus(
    val discovering: Boolean = false,
    val connected: Boolean = false,
    val isGroupOwner: Boolean = false,
    val groupOwnerAddress: String? = null,
    val peers: List<WifiDirectPeer> = emptyList(),
    val lastMessage: String = "Idle",
)

/**
 * Real Android `WifiP2pManager` peer discovery & group-connection controller (`Phase 3`).
 * Gracefully degrades when Wi-Fi Direct hardware or runtime permissions are unavailable.
 */
public class AndroidWifiDirectBridge(
    context: Context,
) {
    private val appContext: Context = context.applicationContext
    private val manager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    @Volatile
    private var channel: WifiP2pManager.Channel? = null

    @Volatile
    private var receiverRegistered: Boolean = false

    private val _status = MutableStateFlow(WifiDirectStatus())
    public val status: StateFlow<WifiDirectStatus> = _status.asStateFlow()

    public fun hasRequiredWifiPermissions(): Boolean {
        val perm =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
        return ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    public fun startDiscovery(): Boolean {
        val mgr = manager
        val ready = mgr != null && hasRequiredWifiPermissions()
        return if (!ready) {
            _status.value = _status.value.copy(lastMessage = "Wi-Fi Direct unavailable or permission missing")
            false
        } else {
            val ch = channel ?: mgr.initialize(appContext, Looper.getMainLooper(), null).also { channel = it }
            registerReceiverIfNeeded()
            mgr.discoverPeers(
                ch,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        _status.value = _status.value.copy(discovering = true, lastMessage = "Discovering Wi-Fi peers")
                    }

                    override fun onFailure(reason: Int) {
                        _status.value = _status.value.copy(discovering = false, lastMessage = "Discovery error $reason")
                    }
                },
            )
            true
        }
    }

    @SuppressLint("MissingPermission")
    public fun connectToPeer(deviceAddress: String): Boolean {
        val mgr = manager
        val ch = channel
        return if (mgr == null || ch == null || !hasRequiredWifiPermissions()) {
            false
        } else {
            val config = WifiP2pConfig().apply { this.deviceAddress = deviceAddress }
            mgr.connect(
                ch,
                config,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        _status.value = _status.value.copy(lastMessage = "Connecting to $deviceAddress")
                    }

                    override fun onFailure(reason: Int) {
                        _status.value = _status.value.copy(lastMessage = "Connect failed ($reason)")
                    }
                },
            )
            true
        }
    }

    @SuppressLint("MissingPermission")
    public fun stop() {
        val mgr = manager
        val ch = channel
        if (mgr != null && ch != null && hasRequiredWifiPermissions()) {
            runCatching { mgr.stopPeerDiscovery(ch, null) }
            runCatching { mgr.removeGroup(ch, null) }
        }
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(p2pReceiver) }
            receiverRegistered = false
        }
        _status.value = WifiDirectStatus(lastMessage = "Stopped")
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter =
            IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
        ContextCompat.registerReceiver(appContext, p2pReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private val p2pReceiver =
        object : BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                val mgr = manager
                val ch = channel
                if (mgr != null && ch != null && hasRequiredWifiPermissions()) {
                    handleP2pBroadcast(mgr, ch, intent)
                }
            }
        }

    @SuppressLint("MissingPermission")
    private fun handleP2pBroadcast(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        intent: Intent,
    ) {
        when (intent.action) {
            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION ->
                mgr.requestPeers(ch) { peerList ->
                    val mapped =
                        peerList.deviceList.map { device: WifiP2pDevice ->
                            WifiDirectPeer(device.deviceName ?: "Wi-Fi Peer", device.deviceAddress)
                        }
                    _status.value = _status.value.copy(peers = mapped, lastMessage = "${mapped.size} peer(s)")
                }
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION ->
                mgr.requestConnectionInfo(ch) { info ->
                    val host = info?.groupOwnerAddress?.hostAddress
                    _status.value =
                        _status.value.copy(
                            connected = info?.groupFormed == true,
                            isGroupOwner = info?.isGroupOwner == true,
                            groupOwnerAddress = host,
                            lastMessage = if (host != null) "Connected (GO: $host)" else "Disconnected",
                        )
                }
        }
    }
}
