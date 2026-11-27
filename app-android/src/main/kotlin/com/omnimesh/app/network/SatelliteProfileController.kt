package com.omnimesh.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.omnimesh.core.service.InternetMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public enum class ConnectivityProfileMode {
    AUTO_OS,
    FORCE_STANDARD,
    FORCE_SATELLITE_SLOW_LINK,
}

public data class SatelliteLinkPolicy(
    val profileMode: ConnectivityProfileMode = ConnectivityProfileMode.AUTO_OS,
    val osDetectedSatellite: Boolean = false,
    val isSlowLinkActive: Boolean = false,
    val maxMessageBytes: Int = STANDARD_MAX_MESSAGE_BYTES,
    val requestTimeoutMs: Long = STANDARD_TIMEOUT_MS,
    val bridgeAllowed: Boolean = true,
    val largeTransfersAllowed: Boolean = true,
    val internetTransmissionPermitted: Boolean = false,
) {
    public companion object {
        public const val STANDARD_MAX_MESSAGE_BYTES: Int = 3_584
        public const val SATELLITE_TINY_MESSAGE_BYTES: Int = 256
        public const val STANDARD_TIMEOUT_MS: Long = 15_000L
        public const val SATELLITE_EXTENDED_TIMEOUT_MS: Long = 90_000L
    }
}

/**
 * Phase 7 Satellite Direct-to-Cell / NTN slow-link profile controller (`OmniMesh-Project-Doc.md` Phase 7).
 *
 * Detects OS satellite hints (Android 15+/API 35+ `TRANSPORT_SATELLITE`), supports manual override,
 * disables bridging & large transfers on slow links, and strictly honors global [InternetMode] opt-in.
 */
public class SatelliteProfileController {
    private val _policy = MutableStateFlow(SatelliteLinkPolicy())
    public val policy: StateFlow<SatelliteLinkPolicy> = _policy.asStateFlow()

    public fun evaluate(
        internetMode: InternetMode,
        profileMode: ConnectivityProfileMode = _policy.value.profileMode,
        osDetectedSatellite: Boolean = _policy.value.osDetectedSatellite,
    ): SatelliteLinkPolicy {
        val slowActive =
            when (profileMode) {
                ConnectivityProfileMode.AUTO_OS -> osDetectedSatellite
                ConnectivityProfileMode.FORCE_STANDARD -> false
                ConnectivityProfileMode.FORCE_SATELLITE_SLOW_LINK -> true
            }
        val internetEnabled = internetMode != InternetMode.OFF
        val computed =
            SatelliteLinkPolicy(
                profileMode = profileMode,
                osDetectedSatellite = osDetectedSatellite,
                isSlowLinkActive = slowActive,
                maxMessageBytes =
                    if (slowActive) {
                        SatelliteLinkPolicy.SATELLITE_TINY_MESSAGE_BYTES
                    } else {
                        SatelliteLinkPolicy.STANDARD_MAX_MESSAGE_BYTES
                    },
                requestTimeoutMs =
                    if (slowActive) {
                        SatelliteLinkPolicy.SATELLITE_EXTENDED_TIMEOUT_MS
                    } else {
                        SatelliteLinkPolicy.STANDARD_TIMEOUT_MS
                    },
                bridgeAllowed = internetMode == InternetMode.BRIDGE && !slowActive,
                largeTransfersAllowed = !slowActive,
                internetTransmissionPermitted = internetEnabled,
            )
        _policy.value = computed
        return computed
    }

    public companion object {
        public fun detectOsSatelliteTransport(context: Context): Boolean {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            return if (caps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE)
            } else {
                false
            }
        }
    }
}
