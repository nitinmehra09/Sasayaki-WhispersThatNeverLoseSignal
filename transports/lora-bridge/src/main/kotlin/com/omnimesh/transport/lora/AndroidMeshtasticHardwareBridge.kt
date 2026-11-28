package com.omnimesh.transport.lora

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Real Android hardware [MeshtasticLinkBridge] supporting both Meshtastic BLE GATT (`ToRadio` /
 * `FromRadio` / `FromNum`) and USB-OTG bulk serial (`0x94 0xC3` framing) links (`Phase 5`).
 */
public class AndroidMeshtasticHardwareBridge(
    context: Context,
) : MeshtasticLinkBridge {
    private val appContext: Context = context.applicationContext
    private val usbManager: UsbManager? = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    @Volatile
    private var activeGatt: BluetoothGatt? = null

    @Volatile
    private var toRadioChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var fromRadioChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var usbConnection: UsbDeviceConnection? = null

    @Volatile
    private var usbOutEndpoint: UsbEndpoint? = null

    @Volatile
    private var usbInEndpoint: UsbEndpoint? = null

    private val _inboundPrivatePackets = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    public val inboundPrivatePackets: SharedFlow<ByteArray> = _inboundPrivatePackets.asSharedFlow()

    public fun listAttachedUsbSerialDevices(): List<UsbDevice> {
        val map = usbManager?.deviceList
        return map?.values?.toList().orEmpty()
    }

    @SuppressLint("MissingPermission")
    public fun connectBleNode(device: BluetoothDevice): Boolean {
        if (!hasBleConnectPermission()) return false
        disconnect()
        activeGatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        return activeGatt != null
    }

    public fun connectUsbNode(device: UsbDevice): Boolean {
        val mgr = usbManager
        val hasPerm = mgr != null && mgr.hasPermission(device)
        return if (!hasPerm) {
            false
        } else {
            openUsbEndpoints(mgr, device)
        }
    }

    @SuppressLint("MissingPermission")
    public fun disconnect() {
        if (hasBleConnectPermission()) {
            runCatching { activeGatt?.disconnect() }
            runCatching { activeGatt?.close() }
        }
        activeGatt = null
        toRadioChar = null
        fromRadioChar = null
        runCatching { usbConnection?.close() }
        usbConnection = null
        usbOutEndpoint = null
        usbInEndpoint = null
    }

    @SuppressLint("MissingPermission")
    override suspend fun sendPrivateAppPacket(encryptedPacket: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            val proto = MeshtasticProtobufCodec.encodeToRadioPrivateApp(encryptedPacket)
            val gatt = activeGatt
            val tx = toRadioChar
            val conn = usbConnection
            val outEp = usbOutEndpoint
            when {
                gatt != null && tx != null && hasBleConnectPermission() -> writeToRadioBle(gatt, tx, proto)
                conn != null && outEp != null -> {
                    val framed = MeshtasticProtobufCodec.wrapUsbSerialFrame(proto)
                    conn.bulkTransfer(outEp, framed, framed.size, USB_TIMEOUT_MS) == framed.size
                }
                else -> false
            }
        }

    /**
     * Reads one Meshtastic `FromRadio` USB-OTG frame if attached and emits any `PRIVATE_APP (256)` payload.
     */
    public suspend fun pollUsbInboundOnce(): ByteArray? =
        withContext(Dispatchers.IO) {
            val conn = usbConnection
            val inEp = usbInEndpoint
            if (conn == null || inEp == null) {
                null
            } else {
                val buf = ByteArray(MeshtasticProtobufCodec.MAX_PROTOBUF_FRAME_BYTES + 4)
                val n = conn.bulkTransfer(inEp, buf, buf.size, USB_TIMEOUT_MS)
                val proto = if (n > 4) MeshtasticProtobufCodec.unwrapUsbSerialFrame(buf.copyOf(n)) else null
                val payload = proto?.let(MeshtasticProtobufCodec::decodePrivateAppPayload)
                if (payload != null) {
                    _inboundPrivatePackets.tryEmit(payload)
                }
                payload
            }
        }

    private fun openUsbEndpoints(
        mgr: UsbManager,
        device: UsbDevice,
    ): Boolean {
        val conn = mgr.openDevice(device) ?: return false
        var outEp: UsbEndpoint? = null
        var inEp: UsbEndpoint? = null
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                }
            }
            if (outEp != null && inEp != null && conn.claimInterface(intf, true)) {
                break
            }
        }
        val ok = outEp != null && inEp != null
        if (ok) {
            usbConnection = conn
            usbOutEndpoint = outEp
            usbInEndpoint = inEp
        } else {
            conn.close()
        }
        return ok
    }

    private fun hasBleConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeToRadioBle(
        gatt: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        proto: ByteArray,
    ): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(char, proto, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothGatt.GATT_SUCCESS
        } else {
            char.value = proto
            gatt.writeCharacteristic(char)
        }

    private val gattCallback =
        object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(
                gatt: BluetoothGatt,
                status: Int,
                newState: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    gatt.discoverServices()
                } else {
                    toRadioChar = null
                    fromRadioChar = null
                }
            }

            @SuppressLint("MissingPermission")
            @Suppress("DEPRECATION")
            override fun onServicesDiscovered(
                gatt: BluetoothGatt,
                status: Int,
            ) {
                val service = gatt.getService(MeshtasticProtobufCodec.MESHTASTIC_SERVICE_UUID) ?: return
                toRadioChar = service.getCharacteristic(MeshtasticProtobufCodec.TORADIO_CHAR_UUID)
                fromRadioChar = service.getCharacteristic(MeshtasticProtobufCodec.FROMRADIO_CHAR_UUID)
                val fromNum = service.getCharacteristic(MeshtasticProtobufCodec.FROMNUM_CHAR_UUID)
                if (fromNum != null) {
                    gatt.setCharacteristicNotification(fromNum, true)
                    fromNum.getDescriptor(CCCD_UUID)?.let { cccd ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        } else {
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            gatt.writeDescriptor(cccd)
                        }
                    }
                }
            }

            @SuppressLint("MissingPermission")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                if (characteristic.uuid == MeshtasticProtobufCodec.FROMNUM_CHAR_UUID) {
                    fromRadioChar?.let { gatt.readCharacteristic(it) }
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS &&
                    characteristic.uuid == MeshtasticProtobufCodec.FROMRADIO_CHAR_UUID &&
                    value.isNotEmpty()
                ) {
                    MeshtasticProtobufCodec.decodePrivateAppPayload(value)?.let { payload ->
                        _inboundPrivatePackets.tryEmit(payload)
                    }
                }
            }
        }

    private companion object {
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val USB_TIMEOUT_MS: Int = 2_000
    }
}
