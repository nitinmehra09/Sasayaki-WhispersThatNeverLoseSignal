package com.omnimesh.app.spike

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
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

public data class DiscoveredSpikePeer(
    val address: String,
    val name: String,
    val rssi: Int,
    val ephemeralIdHex: String,
    val lastSeenElapsedMillis: Long,
)

public data class BleSpikeUiState(
    val deviceModel: String = "${Build.MANUFACTURER} ${Build.MODEL}",
    val androidVersion: String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
    val bluetoothEnabled: Boolean = false,
    val multipleAdvSupported: Boolean = false,
    val extendedAdvSupported: Boolean = false,
    val permissionsGranted: Boolean = false,
    val isForegroundServiceActive: Boolean = false,
    val isAdvertising: Boolean = false,
    val isScanning: Boolean = false,
    val ephemeralIdHex: String = "",
    val connectedPeerAddress: String? = null,
    val negotiatedMtu: Int = BleSpikeConfig.DEFAULT_MTU,
    val peers: List<DiscoveredSpikePeer> = emptyList(),
    val logs: List<String> = emptyList(),
)

/**
 * Self-contained BLE feasibility probe for Phase 0 (`B0.1`).
 * Exercises advertising with rotating ephemeral ID, filtered scanning, GATT echo server,
 * MTU negotiation, and raw-frame round-trip latency measurements.
 */
public class BleSpikeController(
    private val context: Context,
) {
    private val appContext: Context = context.applicationContext
    private val bluetoothManager: BluetoothManager? =
        appContext.getSystemService(BluetoothManager::class.java)
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val secureRandom = SecureRandom()
    private val sequenceCounter = AtomicInteger(1)
    private val pendingSendTimes = ConcurrentHashMap<Int, Long>()
    private val discoveredDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val subscribedCentrals = ConcurrentHashMap.newKeySet<BluetoothDevice>()

    private var gattServer: BluetoothGattServer? = null
    private var rxCharacteristic: BluetoothGattCharacteristic? = null
    private var activeGattClient: BluetoothGatt? = null
    private var activeTxCharacteristic: BluetoothGattCharacteristic? = null

    private val _state = MutableStateFlow(BleSpikeUiState())
    public val state: StateFlow<BleSpikeUiState> = _state.asStateFlow()

    public fun refreshCapabilities() {
        val adapter = bluetoothAdapter
        val granted = hasAllRequiredPermissions()
        val multiAdv = adapter?.isMultipleAdvertisementSupported == true
        val extendedAdv =
            if (adapter != null) {
                adapter.isLeExtendedAdvertisingSupported
            } else {
                false
            }
        _state.update { current ->
            current.copy(
                bluetoothEnabled = adapter?.isEnabled == true,
                multipleAdvSupported = multiAdv,
                extendedAdvSupported = extendedAdv,
                permissionsGranted = granted,
            )
        }
    }

    public fun hasAllRequiredPermissions(): Boolean =
        BleSpikeConfig.requiredPermissionsForApi(Build.VERSION.SDK_INT).all { permission ->
            ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
        }

    public fun startForegroundSpikeService() {
        if (!hasAllRequiredPermissions()) {
            appendLog("Cannot start connectedDevice service: missing required runtime permissions")
            return
        }
        BleSpikeForegroundService.start(appContext)
        _state.update { it.copy(isForegroundServiceActive = true) }
        appendLog("Started connectedDevice foreground service")
    }

    public fun stopForegroundSpikeService() {
        BleSpikeForegroundService.stop(appContext)
        _state.update { it.copy(isForegroundServiceActive = false) }
        appendLog("Stopped connectedDevice foreground service")
    }

    @SuppressLint("MissingPermission")
    public fun startPeripheralAndAdvertise() {
        val adapter = requireReadyAdapter("advertising/GATT server") ?: return
        openGattServer()
        val advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            appendLog("Device does not expose BluetoothLeAdvertiser (peripheral mode unsupported)")
            return
        }

        val ephemeralId = ByteArray(BleSpikeConfig.EPHEMERAL_ID_BYTES).also(secureRandom::nextBytes)
        val ephemeralHex = ephemeralId.joinToString(separator = "") { "%02x".format(it) }
        val settings =
            AdvertiseSettings
                .Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setConnectable(true)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .build()
        val serviceParcelUuid = ParcelUuid(BleSpikeConfig.SPIKE_SERVICE_UUID)
        val advertiseData =
            AdvertiseData
                .Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(serviceParcelUuid)
                .addServiceData(serviceParcelUuid, ephemeralId)
                .build()

        advertiser.stopAdvertising(advertiseCallback)
        advertiser.startAdvertising(settings, advertiseData, advertiseCallback)
        _state.update { it.copy(ephemeralIdHex = ephemeralHex) }
        appendLog("Requested BLE advertising with ephemeralId=$ephemeralHex")
    }

    @SuppressLint("MissingPermission")
    public fun stopPeripheralAndAdvertise() {
        if (hasAllRequiredPermissions()) {
            bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
            gattServer?.close()
        }
        gattServer = null
        rxCharacteristic = null
        subscribedCentrals.clear()
        _state.update { it.copy(isAdvertising = false) }
        appendLog("Stopped BLE advertising and GATT server")
    }

    @SuppressLint("MissingPermission")
    public fun startFilteredScan() {
        val adapter = requireReadyAdapter("scanning") ?: return
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            appendLog("BluetoothLeScanner unavailable")
            return
        }

        val filter =
            ScanFilter
                .Builder()
                .setServiceUuid(ParcelUuid(BleSpikeConfig.SPIKE_SERVICE_UUID))
                .build()
        val settings =
            ScanSettings
                .Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .build()

        scanner.startScan(listOf(filter), settings, scanCallback)
        _state.update { it.copy(isScanning = true) }
        appendLog("Started ScanFilter scan for UUID=${BleSpikeConfig.SPIKE_SERVICE_UUID}")
    }

    private fun requireReadyAdapter(operation: String): BluetoothAdapter? {
        refreshCapabilities()
        val adapter = bluetoothAdapter
        val ready =
            when {
                adapter == null || !adapter.isEnabled -> {
                    appendLog("Bluetooth is unavailable or turned off")
                    null
                }
                !hasAllRequiredPermissions() -> {
                    appendLog("Missing BLE permissions for $operation")
                    null
                }
                else -> adapter
            }
        return ready
    }

    @SuppressLint("MissingPermission")
    public fun stopScan() {
        if (hasAllRequiredPermissions()) {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        }
        _state.update { it.copy(isScanning = false) }
        appendLog("Stopped BLE scan")
    }

    @SuppressLint("MissingPermission")
    public fun connectToPeer(address: String) {
        if (!hasAllRequiredPermissions()) {
            appendLog("Missing BLUETOOTH_CONNECT permission")
            return
        }
        val device = discoveredDevices[address]
        if (device == null) {
            appendLog("Peer $address not in scan cache")
            return
        }
        activeGattClient?.close()
        activeTxCharacteristic = null
        appendLog("Connecting GATT client to $address...")
        activeGattClient =
            device.connectGatt(
                appContext,
                false,
                gattClientCallback,
                BluetoothDevice.TRANSPORT_LE,
            )
    }

    @SuppressLint("MissingPermission")
    public fun disconnectPeer() {
        if (hasAllRequiredPermissions()) {
            activeGattClient?.disconnect()
            activeGattClient?.close()
        }
        activeGattClient = null
        activeTxCharacteristic = null
        _state.update {
            it.copy(
                connectedPeerAddress = null,
                negotiatedMtu = BleSpikeConfig.DEFAULT_MTU,
            )
        }
        appendLog("Disconnected GATT client")
    }

    @SuppressLint("MissingPermission")
    public fun sendRawPing(payloadSizeBytes: Int) {
        if (!hasAllRequiredPermissions()) {
            appendLog("Missing BLUETOOTH_CONNECT permission")
            return
        }
        val gatt = activeGattClient
        val txChar = activeTxCharacteristic
        if (gatt == null || txChar == null) {
            appendLog("Not connected or TX characteristic not discovered yet")
            return
        }
        val sequence = sequenceCounter.getAndIncrement()
        val frame = BleSpikeConfig.buildTestFrame(sequence, payloadSizeBytes)
        pendingSendTimes[sequence] = SystemClock.elapsedRealtime()

        val initiated = writeCharacteristicCompat(gatt, txChar, frame)
        appendLog("TX seq=$sequence size=${frame.size}B initiated=$initiated")
    }

    public fun release() {
        stopScan()
        disconnectPeer()
        stopPeripheralAndAdvertise()
        stopForegroundSpikeService()
    }

    @SuppressLint("MissingPermission")
    private fun openGattServer() {
        gattServer?.close()
        val server = bluetoothManager?.openGattServer(appContext, gattServerCallback)
        if (server == null) {
            appendLog("Failed to open BluetoothGattServer")
            return
        }
        val txChar =
            BluetoothGattCharacteristic(
                BleSpikeConfig.SPIKE_TX_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
        val rxChar =
            BluetoothGattCharacteristic(
                BleSpikeConfig.SPIKE_RX_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        BleSpikeConfig.CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                    ),
                )
            }
        val service =
            BluetoothGattService(
                BleSpikeConfig.SPIKE_SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY,
            ).apply {
                addCharacteristic(txChar)
                addCharacteristic(rxChar)
            }
        server.addService(service)
        gattServer = server
        rxCharacteristic = rxChar
        appendLog("Opened GATT echo server")
    }

    private val advertiseCallback =
        object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                _state.update { it.copy(isAdvertising = true) }
                appendLog("BLE advertising active")
            }

            override fun onStartFailure(errorCode: Int) {
                _state.update { it.copy(isAdvertising = false) }
                appendLog("BLE advertising failed: errorCode=$errorCode")
            }
        }

    private val scanCallback =
        object : ScanCallback() {
            @SuppressLint("MissingPermission")
            override fun onScanResult(
                callbackType: Int,
                result: ScanResult,
            ) {
                val device = result.device ?: return
                val address = device.address ?: return
                discoveredDevices[address] = device
                val serviceData = result.scanRecord?.getServiceData(ParcelUuid(BleSpikeConfig.SPIKE_SERVICE_UUID))
                val ephemeralHex = serviceData?.joinToString(separator = "") { "%02x".format(it) }.orEmpty()
                val peerName =
                    if (hasAllRequiredPermissions()) {
                        device.name ?: "OmniMesh Peer"
                    } else {
                        "OmniMesh Peer"
                    }
                val peer =
                    DiscoveredSpikePeer(
                        address = address,
                        name = peerName,
                        rssi = result.rssi,
                        ephemeralIdHex = ephemeralHex,
                        lastSeenElapsedMillis = SystemClock.elapsedRealtime(),
                    )
                _state.update { current ->
                    val updated =
                        current.peers
                            .filterNot { it.address == address }
                            .plus(peer)
                            .sortedByDescending { it.rssi }
                    current.copy(peers = updated)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                _state.update { it.copy(isScanning = false) }
                appendLog("BLE scan failed: errorCode=$errorCode")
            }
        }

    private val gattServerCallback =
        object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(
                device: BluetoothDevice,
                status: Int,
                newState: Int,
            ) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    subscribedCentrals.remove(device)
                }
                appendLog("Server link ${device.address} state=$newState status=$status")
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
                if (descriptor.uuid == BleSpikeConfig.CCCD_UUID) {
                    val enable = value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
                    if (enable) {
                        subscribedCentrals.add(device)
                    } else {
                        subscribedCentrals.remove(device)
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
                val payload = value
                val rxChar = rxCharacteristic
                val server = gattServer
                if (payload != null) {
                    val seq = BleSpikeConfig.parseTestFrameSequence(payload)
                    appendLog("Server RX from ${device.address} seq=$seq size=${payload.size}B — echoing")
                    if (rxChar != null && server != null && subscribedCentrals.contains(device)) {
                        notifyCharacteristicCompat(server, device, rxChar, payload)
                    }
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
                val address = gatt.device.address
                appendLog("Client link $address state=$newState status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    _state.update { it.copy(connectedPeerAddress = address) }
                    gatt.requestMtu(BleSpikeConfig.REQUESTED_MTU)
                } else {
                    _state.update {
                        it.copy(
                            connectedPeerAddress = null,
                            negotiatedMtu = BleSpikeConfig.DEFAULT_MTU,
                        )
                    }
                    activeTxCharacteristic = null
                }
            }

            @SuppressLint("MissingPermission")
            override fun onMtuChanged(
                gatt: BluetoothGatt,
                mtu: Int,
                status: Int,
            ) {
                appendLog("Negotiated MTU=$mtu (usable=${mtu - 3}B) status=$status")
                _state.update { it.copy(negotiatedMtu = mtu) }
                gatt.discoverServices()
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(
                gatt: BluetoothGatt,
                status: Int,
            ) {
                val service = gatt.getService(BleSpikeConfig.SPIKE_SERVICE_UUID)
                activeTxCharacteristic = service?.getCharacteristic(BleSpikeConfig.SPIKE_TX_CHAR_UUID)
                val rxChar = service?.getCharacteristic(BleSpikeConfig.SPIKE_RX_CHAR_UUID)
                if (rxChar != null) {
                    gatt.setCharacteristicNotification(rxChar, true)
                    val cccd = rxChar.getDescriptor(BleSpikeConfig.CCCD_UUID)
                    if (cccd != null) {
                        writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    }
                }
                appendLog(
                    "Services discovered status=$status txReady=${activeTxCharacteristic != null} " +
                        "rxReady=${rxChar != null}",
                )
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                handleEchoPayload(value)
            }

            @Deprecated("Required for Android API 26–32 compatibility")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    characteristic.value?.let(::handleEchoPayload)
                }
            }
        }

    private fun handleEchoPayload(payload: ByteArray) {
        val sequence = BleSpikeConfig.parseTestFrameSequence(payload)
        val sentAt = sequence?.let(pendingSendTimes::remove)
        val rttMillis = sentAt?.let { SystemClock.elapsedRealtime() - it }
        appendLog("ECHO RX seq=$sequence size=${payload.size}B rttMs=${rttMillis ?: "n/a"}")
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
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            server.notifyCharacteristicChanged(device, characteristic, false, value)
        } else {
            characteristic.value = value
            server.notifyCharacteristicChanged(device, characteristic, false)
        }
    }

    private fun appendLog(entry: String) {
        val timestampSeconds = SystemClock.elapsedRealtime() / 1_000L
        _state.update { current ->
            val updated = (listOf("[${timestampSeconds}s] $entry") + current.logs).take(MAX_LOG_ENTRIES)
            current.copy(logs = updated)
        }
    }

    private companion object {
        private const val MAX_LOG_ENTRIES: Int = 60
    }
}
