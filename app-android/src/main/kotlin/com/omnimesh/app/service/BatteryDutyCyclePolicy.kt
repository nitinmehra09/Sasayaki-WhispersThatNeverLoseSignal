package com.omnimesh.app.service

public enum class DutyCycleTier {
    PERFORMANCE,
    BALANCED,
    POWER_SAVER,
    CRITICAL_CONSERVE,
}

public data class BatteryDutyCycleDecision(
    val tier: DutyCycleTier,
    val bleScanWindowMs: Long,
    val bleScanIntervalMs: Long,
    val allowThirdPartyBridging: Boolean,
    val allowBackgroundRelay: Boolean,
)

/**
 * Phase 8 adaptive BLE duty-cycling and bridge battery protection (`OmniMesh-Project-Doc.md` Phase 8
 * & `protocol-spec.md` §8.3: pause third-party bridging below 20% battery when unplugged).
 */
public object BatteryDutyCyclePolicy {
    public const val BRIDGE_MIN_BATTERY_PERCENT: Int = 20
    public const val CRITICAL_BATTERY_PERCENT: Int = 10

    public fun evaluate(
        batteryPercent: Int,
        isCharging: Boolean,
        userLowPowerPreference: Boolean = false,
    ): BatteryDutyCycleDecision {
        val clamped = batteryPercent.coerceIn(0, 100)
        return when {
            isCharging && !userLowPowerPreference ->
                BatteryDutyCycleDecision(
                    tier = DutyCycleTier.PERFORMANCE,
                    bleScanWindowMs = 5_000L,
                    bleScanIntervalMs = 10_000L,
                    allowThirdPartyBridging = true,
                    allowBackgroundRelay = true,
                )
            clamped < CRITICAL_BATTERY_PERCENT && !isCharging ->
                BatteryDutyCycleDecision(
                    tier = DutyCycleTier.CRITICAL_CONSERVE,
                    bleScanWindowMs = 1_500L,
                    bleScanIntervalMs = 60_000L,
                    allowThirdPartyBridging = false,
                    allowBackgroundRelay = false,
                )
            clamped < BRIDGE_MIN_BATTERY_PERCENT || userLowPowerPreference ->
                BatteryDutyCycleDecision(
                    tier = DutyCycleTier.POWER_SAVER,
                    bleScanWindowMs = 2_000L,
                    bleScanIntervalMs = 30_000L,
                    allowThirdPartyBridging = isCharging,
                    allowBackgroundRelay = true,
                )
            else ->
                BatteryDutyCycleDecision(
                    tier = DutyCycleTier.BALANCED,
                    bleScanWindowMs = 3_000L,
                    bleScanIntervalMs = 15_000L,
                    allowThirdPartyBridging = true,
                    allowBackgroundRelay = true,
                )
        }
    }
}
