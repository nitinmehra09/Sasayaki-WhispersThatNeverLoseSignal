package com.omnimesh.transport.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Real Android BLE implementation of [BleRadioBridge] (`B1.2`).
 *
 * Hardened for real dual-role Android phones:
 * - Avoids Android's 5-scans-per-30s throttle by never restarting an active scan/advertiser on periodic ticks.
 * - Falls back automatically to Service-UUID-only primary advertising if an OEM chipset rejects scan-response data.
 * - Guards against Android's dual-role shared-ACL `requestMtu` deadlock with a 1.2s fallback to `discoverServices`.
 * - Evicts failed/half-open GATT client links immediately so scanning reconnects cleanly.
 * - Tracks [BluetoothAdapter.ACTION_STATE_CHANGED] to recover seamlessly when Bluetooth toggles OFF -> ON.
 */
@Suppress("TooManyFunctions")
public class AndroidBleRadioBridge(
    context: Context,
) : BleRadioBridge {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager: BluetoothManager? =
        appContext.getSystemService(BluetoothManager::class.java)
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val clientLinks = ConcurrentHashMap<String, BluetoothGatt>()
    private val connectingSinceMs = ConcurrentHashMap<String, Long>()
    private val discoveryStarted = ConcurrentHashMap.newKeySet<String>()
    private val txCharacteristics = ConcurrentHashMap<String, BluetoothGattCharacteristic>()
    private val subscribedCentrals = ConcurrentHashMap<String, BluetoothDevice>()
    private val negotiatedMtus = ConcurrentHashMap<String, Int>()
    private val peerWriteMutexes = ConcurrentHashMap<String, Mutex>()
    private val pendingClientWrites = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val pendingServerNotifications = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    @Volatile
    private var activeListener: BleRadioEventListener? = null

    @Volatile
    private var gattServer: BluetoothGattServer? = null

    @Volatile
    private var serverRxCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var lastEphemeralId: ByteArray? = null

    @Volatile
    private var isAdvertising: Boolean = false

    @Volatile
    private var isScanning: Boolean = false

    @Volatile
    private var usedFallbackAdvertising: Boolean = false

    @Volatile
    private var stateReceiverRegistered: Boolean = false

    public fun hasRequiredBlePermissions(): Boolean {
        val required =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                listOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                )
            } else {
                listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        return required.all { permission ->
            ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    override fun startRadio(
        ephemeralAdvertisingId: ByteArray,
        listener: BleRadioEventListener,
    ): BleRadioStartResult {
        activeListener = listener
        lastEphemeralId = ephemeralAdvertisingId.copyOf()
        registerBluetoothStateReceiver()
        val adapter = bluetoothAdapter
        return when {
            !hasRequiredBlePermissions() -> BleRadioStartResult.PermissionMissing
            adapter == null || !adapter.isEnabled -> BleRadioStartResult.RadioDisabled
            else -> {
                usedFallbackAdvertising = false
                openGattServer()
                startAdvertising(adapter, ephemeralAdvertisingId, includeScanResponse = true)
                startFilteredScanning(adapter)
                BleRadioStartResult.Started
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun refreshDiscoveryIfIdle() {
        val adapter = bluetoothAdapter
        val advId = lastEphemeralId
        if (!hasRequiredBlePermissions() || adapter == null || !adapter.isEnabled) {
            isAdvertising = false
            isScanning = false
            activeListener?.onRadioStateChanged(
                radioEnabled = adapter?.isEnabled == true,
                permissionsGranted = hasRequiredBlePermissions(),
            )
            return
        }
        evictStaleHalfOpenLinks()
        if (gattServer == null) {
            openGattServer()
        }
        if (!isAdvertising && advId != null) {
            startAdvertising(adapter, advId, includeScanResponse = !usedFallbackAdvertising)
        }
        if (!isScanning) {
            startFilteredScanning(adapter)
        }
    }

    @SuppressLint("MissingPermission")
    override fun stopRadio() {
        unregisterBluetoothStateReceiver()
        mainHandler.removeCallbacksAndMessages(null)
        if (hasRequiredBlePermissions()) {
            runCatching { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) }
            runCatching { bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
            clientLinks.values.forEach { gatt ->
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
            runCatching { gattServer?.close() }
        }
        isAdvertising = false
        isScanning = false
        pendingClientWrites.values.forEach { it.complete(false) }
        pendingClientWrites.clear()
        pendingServerNotifications.values.forEach { it.complete(false) }
        pendingServerNotifications.clear()
        clientLinks.clear()
        connectingSinceMs.clear()
        discoveryStarted.clear()
        txCharacteristics.clear()
        subscribedCentrals.clear()
        negotiatedMtus.clear()
        peerWriteMutexes.clear()
        gattServer = null
        serverRxCharacteristic = null
        activeListener = null
    }

    @SuppressLint("MissingPermission")
    override suspend fun writeChunk(
        peerToken: String,
        chunkBytes: ByteArray,
    ): Boolean {
        if (!hasRequiredBlePermissions()) return false
        val mutex = peerWriteMutexes.computeIfAbsent(peerToken) { Mutex() }
        return mutex.withLock {
            writeChunkLocked(peerToken, chunkBytes)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeChunkLocked(
        peerToken: String,
        chunkBytes: ByteArray,
    ): Boolean {
        val gatt = clientLinks[peerToken]
        val txChar = txCharacteristics[peerToken]
        val clientAttempted = gatt != null && txChar != null
        val clientSucceeded =
            if (clientAttempted) {
                writeClientChunkAwaited(peerToken, requireNotNull(gatt), requireNotNull(txChar), chunkBytes)
            } else {
                false
            }
        val serverSucceeded =
            if (!clientSucceeded) {
                tryNotifyServerChunk(peerToken, chunkBytes)
            } else {
                false
            }
        cleanupAfterWriteAttempt(peerToken, clientAttempted, clientSucceeded, serverSucceeded)
        return clientSucceeded || serverSucceeded
    }

    private suspend fun tryNotifyServerChunk(
        peerToken: String,
        chunkBytes: ByteArray,
    ): Boolean {
        val centralDevice = subscribedCentrals[peerToken]
        val server = gattServer
        val rxChar = serverRxCharacteristic
        val ready = centralDevice != null && server != null && rxChar != null
        return if (ready) {
            notifyServerChunkAwaited(
                peerToken,
                requireNotNull(server),
                requireNotNull(centralDevice),
                requireNotNull(rxChar),
                chunkBytes,
            )
        } else {
            false
        }
    }

    private fun cleanupAfterWriteAttempt(
        peerToken: String,
        clientAttempted: Boolean,
        clientSucceeded: Boolean,
        serverSucceeded: Boolean,
    ) {
        val hasAnyLink = clientLinks.containsKey(peerToken) || subscribedCentrals.containsKey(peerToken)
        when {
            clientAttempted && !clientSucceeded && serverSucceeded -> evictClientLinkOnly(peerToken)
            !clientSucceeded && !serverSucceeded && hasAnyLink -> evictStaleLink(peerToken)
        }
    }

    private suspend fun writeClientChunkAwaited(
        peerToken: String,
        gatt: BluetoothGatt,
        txChar: BluetoothGattCharacteristic,
        chunkBytes: ByteArray,
    ): Boolean {
        val ack = CompletableDeferred<Boolean>()
        pendingClientWrites.put(peerToken, ack)?.complete(false)
        val initiated = runCatching { writeCharacteristicCompat(gatt, txChar, chunkBytes) }.getOrDefault(false)
        val result =
            if (initiated) {
                withTimeoutOrNull(GATT_WRITE_TIMEOUT_MS) { ack.await() } ?: false
            } else {
                false
            }
        pendingClientWrites.remove(peerToken, ack)
        return result
    }

    private suspend fun notifyServerChunkAwaited(
        peerToken: String,
        server: BluetoothGattServer,
        centralDevice: BluetoothDevice,
        rxChar: BluetoothGattCharacteristic,
        chunkBytes: ByteArray,
    ): Boolean {
        val ack = CompletableDeferred<Boolean>()
        pendingServerNotifications.put(peerToken, ack)?.complete(false)
        val initiated =
            runCatching { notifyCharacteristicCompat(server, centralDevice, rxChar, chunkBytes) }.getOrDefault(false)
        val result =
            if (initiated) {
                withTimeoutOrNull(GATT_WRITE_TIMEOUT_MS) { ack.await() } ?: false
            } else {
                false
            }
        pendingServerNotifications.remove(peerToken, ack)
        return result
    }

    private fun evictStaleHalfOpenLinks() {
        val now = System.currentTimeMillis()
        for ((token, startedAt) in connectingSinceMs.entries.toList()) {
            if (!txCharacteristics.containsKey(token) && now - startedAt >= HALF_OPEN_TIMEOUT_MS) {
                evictClientLinkOnly(token)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun evictClientLinkOnly(peerToken: String) {
        val staleGatt = clientLinks.remove(peerToken)
        connectingSinceMs.remove(peerToken)
        discoveryStarted.remove(peerToken)
        txCharacteristics.remove(peerToken)
        pendingClientWrites.remove(peerToken)?.complete(false)
        if (staleGatt != null && hasRequiredBlePermissions()) {
            runCatching { staleGatt.disconnect() }
            runCatching { staleGatt.close() }
        }
        if (!subscribedCentrals.containsKey(peerToken)) {
            negotiatedMtus.remove(peerToken)
            activeListener?.onPeerDisconnected(peerToken)
        }
    }

    @SuppressLint("MissingPermission")
    private fun evictStaleLink(peerToken: String) {
        val staleGatt = clientLinks.remove(peerToken)
        connectingSinceMs.remove(peerToken)
        discoveryStarted.remove(peerToken)
        txCharacteristics.remove(peerToken)
        subscribedCentrals.remove(peerToken)
        negotiatedMtus.remove(peerToken)
        pendingClientWrites.remove(peerToken)?.complete(false)
        pendingServerNotifications.remove(peerToken)?.complete(false)
        if (staleGatt != null && hasRequiredBlePermissions()) {
            runCatching { staleGatt.disconnect() }
            runCatching { staleGatt.close() }
        }
        activeListener?.onPeerDisconnected(peerToken)
    }

    @SuppressLint("MissingPermission")
    private fun openGattServer() {
        runCatching { gattServer?.close() }
        val server = bluetoothManager?.openGattServer(appContext, gattServerCallback) ?: return
        val txChar =
            BluetoothGattCharacteristic(
                BleMeshTransportModule.TX_CHARACTERISTIC_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
        val rxChar =
            BluetoothGattCharacteristic(
                BleMeshTransportModule.RX_CHARACTERISTIC_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        BleMeshTransportModule.CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                    ),
                )
            }
        val service =
            BluetoothGattService(
                BleMeshTransportModule.SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY,
            ).apply {
                addCharacteristic(txChar)
                addCharacteristic(rxChar)
            }
        server.addService(service)
        gattServer = server
        serverRxCharacteristic = rxChar
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising(
        adapter: BluetoothAdapter,
        ephemeralId: ByteArray,
        includeScanResponse: Boolean,
    ) {
        val advertiser = adapter.bluetoothLeAdvertiser ?: return
        val settings =
            AdvertiseSettings
                .Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTimeout(0)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .build()
        val serviceUuid = ParcelUuid(BleMeshTransportModule.SERVICE_UUID)
        val advertiseData =
            AdvertiseData
                .Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(serviceUuid)
                .build()
        runCatching { advertiser.stopAdvertising(advertiseCallback) }
        isAdvertising = false
        if (includeScanResponse) {
            val scanResponse =
                AdvertiseData
                    .Builder()
                    .setIncludeDeviceName(false)
                    .addServiceData(serviceUuid, ephemeralId)
                    .build()
            advertiser.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
        } else {
            advertiser.startAdvertising(settings, advertiseData, advertiseCallback)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startFilteredScanning(adapter: BluetoothAdapter) {
        val scanner = adapter.bluetoothLeScanner ?: return
        val filter =
            ScanFilter
                .Builder()
                .setServiceUuid(ParcelUuid(BleMeshTransportModule.SERVICE_UUID))
                .build()
        val settings =
            ScanSettings
                .Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
        runCatching { scanner.stopScan(scanCallback) }
        isScanning = true
        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    @SuppressLint("MissingPermission")
    private fun discoverServicesOnce(
        token: String,
        gatt: BluetoothGatt,
    ) {
        if (clientLinks[token] === gatt && discoveryStarted.add(token)) {
            if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                evictClientLinkOnly(token)
            }
        }
    }

    private fun safeChunkMtu(rawMtu: Int): Int = rawMtu.coerceIn(BleLinkFrameCodec.MIN_ATT_MTU, MAX_SAFE_CHUNK_MTU)

    private fun registerBluetoothStateReceiver() {
        if (stateReceiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        runCatching {
            ContextCompat.registerReceiver(appContext, btStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            stateReceiverRegistered = true
        }
    }

    private fun unregisterBluetoothStateReceiver() {
        if (!stateReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(btStateReceiver) }
        stateReceiverRegistered = false
    }

    private val btStateReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_ON) {
                    activeListener?.onRadioStateChanged(true, hasRequiredBlePermissions())
                    refreshDiscoveryIfIdle()
                } else if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    clearLinksOnRadioOff()
                }
            }
        }

    private fun clearLinksOnRadioOff() {
        isAdvertising = false
        isScanning = false
        mainHandler.removeCallbacksAndMessages(null)
        val tokens = (clientLinks.keys + subscribedCentrals.keys).toSet()
        tokens.forEach(::evictStaleLink)
        runCatching { gattServer?.close() }
        gattServer = null
        serverRxCharacteristic = null
        activeListener?.onRadioStateChanged(false, hasRequiredBlePermissions())
    }

    private val advertiseCallback =
        object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                isAdvertising = true
            }

            override fun onStartFailure(errorCode: Int) {
                isAdvertising = false
                if (!usedFallbackAdvertising) {
                    usedFallbackAdvertising = true
                    retryFallbackAdvertisingIfReady()
                }
            }
        }

    private fun retryFallbackAdvertisingIfReady() {
        val adapter = bluetoothAdapter
        val advId = lastEphemeralId
        val ready = adapter?.isEnabled == true && advId != null && hasRequiredBlePermissions()
        if (ready) {
            startAdvertising(requireNotNull(adapter), requireNotNull(advId), includeScanResponse = false)
        }
    }

    private val scanCallback =
        object : ScanCallback() {
            @SuppressLint("MissingPermission")
            override fun onScanResult(
                callbackType: Int,
                result: ScanResult,
            ) {
                val device = result.device
                val token = device?.address
                val alreadyLinked =
                    token != null && (clientLinks.containsKey(token) || subscribedCentrals.containsKey(token))
                val canConnect = device != null && token != null && !alreadyLinked
                if (canConnect && hasRequiredBlePermissions()) {
                    connectingSinceMs[token] = System.currentTimeMillis()
                    discoveryStarted.remove(token)
                    val gatt =
                        device.connectGatt(
                            appContext,
                            false,
                            gattClientCallback,
                            BluetoothDevice.TRANSPORT_LE,
                        )
                    if (gatt != null) {
                        clientLinks[token] = gatt
                    } else {
                        connectingSinceMs.remove(token)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                isScanning = false
            }
        }

    private val gattServerCallback =
        object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(
                device: BluetoothDevice,
                status: Int,
                newState: Int,
            ) {
                val token = device.address ?: return
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    subscribedCentrals.remove(token)
                    pendingServerNotifications.remove(token)?.complete(false)
                    if (!clientLinks.containsKey(token)) {
                        negotiatedMtus.remove(token)
                        activeListener?.onPeerDisconnected(token)
                    }
                }
            }

            @SuppressLint("MissingPermission")
            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                val token = device.address
                if (token != null && descriptor.uuid == BleMeshTransportModule.CCCD_UUID) {
                    val enable = value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
                    if (enable) {
                        subscribedCentrals[token] = device
                        val mtu = safeChunkMtu(negotiatedMtus[token] ?: BleLinkFrameCodec.MIN_ATT_MTU)
                        activeListener?.onPeerConnected(token, mtu)
                    } else {
                        subscribedCentrals.remove(token)
                    }
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
                val token = device.address
                if (token != null && value != null) {
                    activeListener?.onChunkReceived(token, value.copyOf())
                }
            }

            override fun onNotificationSent(
                device: BluetoothDevice,
                status: Int,
            ) {
                device.address?.let { token ->
                    pendingServerNotifications.remove(token)?.complete(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            override fun onMtuChanged(
                device: BluetoothDevice,
                mtu: Int,
            ) {
                device.address?.let { token ->
                    val safeMtu = safeChunkMtu(mtu)
                    negotiatedMtus[token] = safeMtu
                    activeListener?.onPeerMtuUpdated(token, safeMtu)
                }
            }
        }

    private val gattClientCallback =
        object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(
                gatt: BluetoothGatt,
                status: Int,
                newState: Int,
            ) {
                val token = gatt.device.address ?: return
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    val requested = runCatching { gatt.requestMtu(REQUESTED_ATT_MTU) }.getOrDefault(false)
                    if (!requested) {
                        discoverServicesOnce(token, gatt)
                    } else {
                        mainHandler.postDelayed({ discoverServicesOnce(token, gatt) }, MTU_FALLBACK_DELAY_MS)
                    }
                } else {
                    evictClientLinkOnly(token)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onMtuChanged(
                gatt: BluetoothGatt,
                mtu: Int,
                status: Int,
            ) {
                val token = gatt.device.address ?: return
                val safeMtu = safeChunkMtu(mtu)
                negotiatedMtus[token] = safeMtu
                activeListener?.onPeerMtuUpdated(token, safeMtu)
                discoverServicesOnce(token, gatt)
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(
                gatt: BluetoothGatt,
                status: Int,
            ) {
                val token = gatt.device.address ?: return
                val service = gatt.getService(BleMeshTransportModule.SERVICE_UUID)
                val txChar = service?.getCharacteristic(BleMeshTransportModule.TX_CHARACTERISTIC_UUID)
                val rxChar = service?.getCharacteristic(BleMeshTransportModule.RX_CHARACTERISTIC_UUID)
                if (status == BluetoothGatt.GATT_SUCCESS && txChar != null && rxChar != null) {
                    txCharacteristics[token] = txChar
                    connectingSinceMs.remove(token)
                    gatt.setCharacteristicNotification(rxChar, true)
                    val cccd = rxChar.getDescriptor(BleMeshTransportModule.CCCD_UUID)
                    if (cccd != null) {
                        writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        val mtu = safeChunkMtu(negotiatedMtus[token] ?: BleLinkFrameCodec.MIN_ATT_MTU)
                        activeListener?.onPeerConnected(token, mtu)
                    }
                } else {
                    evictClientLinkOnly(token)
                }
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                val token = gatt.device.address ?: return
                if (descriptor.uuid == BleMeshTransportModule.CCCD_UUID) {
                    val mtu = safeChunkMtu(negotiatedMtus[token] ?: BleLinkFrameCodec.MIN_ATT_MTU)
                    activeListener?.onPeerConnected(token, mtu)
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                gatt.device.address?.let { token ->
                    pendingClientWrites.remove(token)?.complete(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                gatt.device.address?.let { token -> activeListener?.onChunkReceived(token, value.copyOf()) }
            }

            @Deprecated("Required for Android API 26–32 compatibility")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    val token = gatt.device.address
                    val payload = characteristic.value
                    if (token != null && payload != null) {
                        activeListener?.onChunkReceived(token, payload.copyOf())
                    }
                }
            }
        }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothGatt.GATT_SUCCESS
        } else {
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            characteristic.value = value
            gatt.writeCharacteristic(characteristic)
        }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun notifyCharacteristicCompat(
        server: BluetoothGattServer,
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            server.notifyCharacteristicChanged(device, characteristic, false, value) ==
                BluetoothGatt.GATT_SUCCESS
        } else {
            characteristic.value = value
            server.notifyCharacteristicChanged(device, characteristic, false)
        }

    private companion object {
        private const val REQUESTED_ATT_MTU: Int = 517
        private const val MAX_SAFE_CHUNK_MTU: Int = 247
        private const val GATT_WRITE_TIMEOUT_MS: Long = 2_500L
        private const val MTU_FALLBACK_DELAY_MS: Long = 1_200L
        private const val HALF_OPEN_TIMEOUT_MS: Long = 8_000L
    }
}
