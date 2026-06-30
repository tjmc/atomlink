package com.atomlink.aoabridge.telemetry

import java.util.Locale

data class GpsTelemetryLite(
    val voltage: Double,
    val remoteVoltage: Double,
    val batteryPct: Int,
    val headingDeg: Double,
    val altitudeM: Double,
    val heightFromHomeM: Double,
    val horizSpeedMs: Double,
    val vertSpeedMs: Double,
    val satelliteCount: Int,
    val latitudeDeg: Double,
    val longitudeDeg: Double,
)

data class FlightStateLite(
    val unlocked: Boolean,
    val flying: Boolean,
    val gpsDataReceived: Boolean,
    val rcConnected: Boolean,
    val indoor: Boolean,
    val attitudeMode: String,
    val speedMode: String,
)

data class FlightSettingsLite(
    val limitHeightM: Int,
    val limitDistanceM: Int,
    val returnHeightM: Int,
    val beginnerMode: Boolean,
)

data class TelemetrySnapshotLite(
    val gps: GpsTelemetryLite?,
    val flightState: FlightStateLite?,
    val flightSettings: FlightSettingsLite?,
    val lastUpdatedAtMs: Long,
) {
    fun toDisplayText(): String {
        if (gps == null && flightState == null && flightSettings == null) {
            return "Waiting for local telemetry..."
        }

        val lines = mutableListOf<String>()
        gps?.let {
            lines += String.format(Locale.US, "Battery: %.3f V / %d%%", it.voltage, it.batteryPct)
            lines += String.format(Locale.US, "RC Batt: %.2f V", it.remoteVoltage)
            lines += String.format(Locale.US, "Heading: %.2f°", it.headingDeg)
            lines += String.format(Locale.US, "Altitude: %.1f m", it.altitudeM)
            lines += String.format(Locale.US, "GPS: sats=%d lat=%.5f lon=%.5f", it.satelliteCount, it.latitudeDeg, it.longitudeDeg)
        }
        flightState?.let {
            lines += "RC: ${if (it.rcConnected) "connected" else "disconnected"}"
            lines += "Flight: ${if (it.flying) "flying" else "grounded"} / ${it.attitudeMode} / ${it.speedMode}"
            lines += "Env: ${if (it.indoor) "indoor" else "outdoor"} / gps=${if (it.gpsDataReceived) "yes" else "no"}"
        }
        flightSettings?.let {
            lines += "Beginner: ${if (it.beginnerMode) "on" else "off"}"
            lines += "Limits: ${it.limitHeightM}m alt / ${it.limitDistanceM}m dist / ${it.returnHeightM}m RTH"
        }
        return lines.joinToString("\n")
    }
}
