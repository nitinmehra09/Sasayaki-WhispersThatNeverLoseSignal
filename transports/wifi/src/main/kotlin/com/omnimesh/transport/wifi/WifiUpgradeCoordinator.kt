package com.omnimesh.transport.wifi

import android.content.Context
import android.content.pm.PackageManager
import com.omnimesh.core.service.TransportKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import kotlin.math.roundToInt

public data class WifiCapabilities(
    val supportsWifiDirect: Boolean,
    val supportsWifiAware: Boolean,
) {
    public val canUpgradeFromBle: Boolean
        get() = supportsWifiDirect || supportsWifiAware
}

public data class ResumableTransferManifest(
    val transferId: String,
    val totalBytes: Long,
    val chunkSizeBytes: Int,
    val chunkCount: Int,
    val sha256Hex: String,
) {
    init {
        require(transferId.isNotBlank()) { "transferId must not be blank" }
        require(totalBytes > 0L) { "totalBytes must be positive" }
        require(chunkSizeBytes > 0) { "chunkSizeBytes must be positive" }
        require(chunkCount > 0) { "chunkCount must be positive" }
    }
}

public enum class WifiUpgradeStage {
    IDLE,
    NEGOTIATING_BLE_UPGRADE,
    CONNECTED,
    TRANSFERRING,
    COMPLETED,
    FAILED,
}

public data class WifiTransferSessionState(
    val stage: WifiUpgradeStage = WifiUpgradeStage.IDLE,
    val peerHint: String? = null,
    val manifest: ResumableTransferManifest? = null,
    val receivedChunkIndices: Set<Int> = emptySet(),
    val errorReason: String? = null,
) {
    public val progressFraction: Float
        get() {
            val total = manifest?.chunkCount ?: 0
            return if (total <= 0) 0f else (receivedChunkIndices.size.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        }

    public fun missingChunkIndices(): List<Int> {
        val total = manifest?.chunkCount ?: return emptyList()
        return (0 until total).filterNot { it in receivedChunkIndices }
    }
}

public data class ImageDimensions(
    val width: Int,
    val height: Int,
)

/**
 * Phase 3 Android BLE-to-Wi-Fi Direct/Aware upgrade coordinator and resumable chunk-bitmap
 * transfer tracker (`OmniMesh-Project-Doc.md` Phase 3).
 *
 * Enforces the large-transfer policy (Wi-Fi or explicitly opted-in internet only) and image
 * downscaling bounds before passing chunk payloads to Person A's Phase 3 chunk/manifest engine.
 */
public class WifiUpgradeCoordinator {
    private val _state = MutableStateFlow(WifiTransferSessionState())
    public val state: StateFlow<WifiTransferSessionState> = _state.asStateFlow()

    public fun beginUpgrade(
        peerHint: String,
        manifest: ResumableTransferManifest,
        previouslyReceivedChunks: Set<Int> = emptySet(),
    ) {
        val validExisting = previouslyReceivedChunks.filter { it in 0 until manifest.chunkCount }.toSet()
        _state.value =
            WifiTransferSessionState(
                stage = WifiUpgradeStage.NEGOTIATING_BLE_UPGRADE,
                peerHint = peerHint,
                manifest = manifest,
                receivedChunkIndices = validExisting,
            )
    }

    public fun onWifiLinkConnected() {
        val current = _state.value
        if (current.stage == WifiUpgradeStage.NEGOTIATING_BLE_UPGRADE) {
            _state.value = current.copy(stage = WifiUpgradeStage.CONNECTED)
        }
    }

    public fun recordChunkReceived(chunkIndex: Int) {
        val current = _state.value
        val manifest = current.manifest
        if (manifest != null && chunkIndex in 0 until manifest.chunkCount) {
            val updated = current.receivedChunkIndices + chunkIndex
            val nextStage =
                if (updated.size == manifest.chunkCount) {
                    WifiUpgradeStage.COMPLETED
                } else {
                    WifiUpgradeStage.TRANSFERRING
                }
            _state.value = current.copy(stage = nextStage, receivedChunkIndices = updated, errorReason = null)
        }
    }

    public fun fail(reason: String) {
        _state.value = _state.value.copy(stage = WifiUpgradeStage.FAILED, errorReason = reason)
    }

    public fun reset() {
        _state.value = WifiTransferSessionState()
    }

    public companion object {
        public const val TRANSPORT_ID: String = "wifi"
        public const val MAX_IMAGE_EDGE_PX: Int = 1_600

        public fun inspectCapabilities(context: Context): WifiCapabilities {
            val pm = context.packageManager
            return WifiCapabilities(
                supportsWifiDirect = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT),
                supportsWifiAware = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE),
            )
        }

        /**
         * Large transfers are strictly restricted to local Wi-Fi or explicitly opted-in internet.
         */
        public fun isLargeTransferAllowed(
            transport: TransportKind,
            internetOptedIn: Boolean,
            isSlowSatelliteProfile: Boolean = false,
        ): Boolean =
            when {
                isSlowSatelliteProfile -> false
                transport == TransportKind.WIFI -> true
                transport == TransportKind.INTERNET_NOSTR -> internetOptedIn
                else -> false
            }

        public fun computeDownscaledDimensions(
            width: Int,
            height: Int,
            maxEdgePx: Int = MAX_IMAGE_EDGE_PX,
        ): ImageDimensions {
            require(width > 0 && height > 0 && maxEdgePx > 0) { "Dimensions must be positive" }
            val longest = max(width, height)
            return if (longest <= maxEdgePx) {
                ImageDimensions(width, height)
            } else {
                val scale = maxEdgePx.toDouble() / longest.toDouble()
                ImageDimensions(
                    width = (width * scale).roundToInt().coerceAtLeast(1),
                    height = (height * scale).roundToInt().coerceAtLeast(1),
                )
            }
        }
    }
}
