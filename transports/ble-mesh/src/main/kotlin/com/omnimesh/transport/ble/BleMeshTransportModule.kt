package com.omnimesh.transport.ble

import java.util.UUID

/**
 * BLE mesh transport constants (`B1.2`).
 * Fixed OmniMesh Service UUID enables Android 8.1+ hardware `ScanFilter` screen-off discovery.
 */
public object BleMeshTransportModule {
    public const val TRANSPORT_ID: String = "ble"
    public const val DEFAULT_MAX_PAYLOAD_BYTES: Int = 480

    public val SERVICE_UUID: UUID = UUID.fromString("0000F1B0-0000-1000-8000-00805F9B34FB")
    public val TX_CHARACTERISTIC_UUID: UUID = UUID.fromString("0000F1B1-0000-1000-8000-00805F9B34FB")
    public val RX_CHARACTERISTIC_UUID: UUID = UUID.fromString("0000F1B2-0000-1000-8000-00805F9B34FB")
    public val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
}
