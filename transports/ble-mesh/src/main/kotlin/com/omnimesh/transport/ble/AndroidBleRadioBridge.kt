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
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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
 * Uses a fixed OmniMesh Service UUID with hardware [ScanFilter] for Android 8.1+ screen-off
 * discovery, places the 128-bit service UUID in the primary ADV packet (21 B <= 31 B) and the
 * rotating 8-byte ephemeral ID (`T-17`) in the scan response (26 B <= 31 B), caps chunking MTU
 * at [MAX_SAFE_CHUNK_MTU] (`247` B) to avoid chipset prepared-write drops, serializes every GATT
 * client write (`onCharacteristicWrite`) and server notification (`onNotificationSent`) per peer,
 * and evicts zombie links on write timeout so scanning immediately reconnects.
 */
public class AndroidBleRadioBridge(
    context: Context,
) : BleRadioBridge {
    private val appContext: Context = context.applicationContext
    private val bluetoothManager: BluetoothManager? =
        appContext.getSystemService(BluetoothManager::class.java)
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val clientLinks = ConcurrentHashMap<String, BluetoothGatt>()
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
        val adapter = bluetoothAdapter
        return when {
            !hasRequiredBlePermissions() -> BleRadioStartResult.PermissionMissing
            adapter == null || !adapter.isEnabled -> BleRadioStartResult.RadioDisabled
            else -> {
                openGattServer()
                startAdvertising(adapter, ephemeralAdvertisingId)
                startFilteredScanning(adapter)
                BleRadioStartResult.Started
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun refreshDiscoveryIfIdle() {
        val adapter = bluetoothAdapter
        val advId = lastEphemeralId
        if (hasRequiredBlePermissions() && adapter?.isEnabled == true && advId != null) {
            startAdvertising(adapter, advId)
            startFilteredScanning(adapter)
        }
    }

    @SuppressLint("MissingPermission")
    override fun stopRadio() {
        if (hasRequiredBlePermissions()) {
            runCatching { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) }
            runCatching { bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
            clientLinks.values.forEach { gatt ->
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
            runCatching { gattServer?.close() }
        }
        pendingClientWrites.values.forEach { it.complete(false) }
        pendingClientWrites.clear()
        pendingServerNotifications.values.forEach { it.complete(false) }
        pendingServerNotifications.clear()
        clientLinks.clear()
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
        val centralDevice = subscribedCentrals[peerToken]
        val server = gattServer
        val rxChar = serverRxCharacteristic

        val clientSucceeded =
            if (gatt != null && txChar != null) {
                writeClientChunkAwaited(peerToken, gatt, txChar, chunkBytes)
            } else {
                false
            }
        val succeeded =
            when {
                clientSucceeded -> true
                centralDevice != null && server != null && rxChar != null ->
                    notifyServerChunkAwaited(peerToken, server, centralDevice, rxChar, chunkBytes)
                else -> false
            }
        if (!succeeded && (gatt != null || centralDevice != null)) {
            evictStaleLink(peerToken)
        }
        return succeeded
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

    @SuppressLint("MissingPermission")
    private fun evictStaleLink(peerToken: String) {
        val staleGatt = clientLinks.remove(peerToken)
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
    ) {
        val advertiser = adapter.bluetoothLeAdvertiser ?: return
        val settings =
            AdvertiseSettings
                .Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setConnectable(true)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .build()
        val serviceUuid = ParcelUuid(BleMeshTransportModule.SERVICE_UUID)
        // Primary ADV packet: 3 B flags + 18 B 128-bit UUID = 21 B (<= 31 B legacy BLE limit).
        val advertiseData =
            AdvertiseData
                .Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(serviceUuid)
                .build()
        // Scan response packet: 2 B header + 16 B UUID + 8 B ephemeral ID = 26 B (<= 31 B limit).
        val scanResponse =
            AdvertiseData
                .Builder()
                .setIncludeDeviceName(false)
                .addServiceData(serviceUuid, ephemeralId)
                .build()
        runCatching { advertiser.stopAdvertising(advertiseCallback) }
        advertiser.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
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
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .build()
        runCatching { scanner.stopScan(scanCallback) }
        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    private fun safeChunkMtu(rawMtu: Int): Int = rawMtu.coerceIn(BleLinkFrameCodec.MIN_ATT_MTU, MAX_SAFE_CHUNK_MTU)

    private val advertiseCallback =
        object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                // Non-fatal: scanning/client mode can still proceed even if peripheral adv fails.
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
                val readyForLink = device != null && token != null && hasRequiredBlePermissions()
                if (readyForLink && !clientLinks.containsKey(token)) {
                    val gatt =
                        device.connectGatt(
                            appContext,
                            false,
                            gattClientCallback,
                            BluetoothDevice.TRANSPORT_LE,
                        )
                    if (gatt != null) {
                        clientLinks[token] = gatt
                    }
                }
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
                    if (!gatt.requestMtu(REQUESTED_ATT_MTU)) {
                        gatt.discoverServices()
                    }
                } else {
                    clientLinks.remove(token)
                    txCharacteristics.remove(token)
                    pendingClientWrites.remove(token)?.complete(false)
                    runCatching { gatt.close() }
                    if (!subscribedCentrals.containsKey(token)) {
                        negotiatedMtus.remove(token)
                        activeListener?.onPeerDisconnected(token)
                    }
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
                gatt.discoverServices()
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
                    gatt.setCharacteristicNotification(rxChar, true)
                    val cccd = rxChar.getDescriptor(BleMeshTransportModule.CCCD_UUID)
                    if (cccd != null) {
                        writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        val mtu = safeChunkMtu(negotiatedMtus[token] ?: BleLinkFrameCodec.MIN_ATT_MTU)
                        activeListener?.onPeerConnected(token, mtu)
                    }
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
        private const val GATT_WRITE_TIMEOUT_MS: Long = 2_000L
    }
}
