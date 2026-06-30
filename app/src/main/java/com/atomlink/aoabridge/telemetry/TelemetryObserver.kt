package com.atomlink.aoabridge.telemetry

import android.os.SystemClock

class TelemetryObserver(
    private val onSnapshot: (TelemetrySnapshotLite) -> Unit,
    private val broadcastIntervalMs: Long = 500,
) {
    private var gps: GpsTelemetryLite? = null
    private var flightState: FlightStateLite? = null
    private var flightSettings: FlightSettingsLite? = null
    private var lastBroadcastAtMs: Long = 0L

    fun reset() {
        gps = null
        flightState = null
        flightSettings = null
        lastBroadcastAtMs = 0L
    }

    fun onAoAFrame(outerType: Int, payload: ByteArray) {
        var changed = false
        InnerFrameParser.parse(outerType, payload) { update ->
            update.gps?.let {
                gps = it
                changed = true
            }
            update.flightState?.let {
                flightState = it
                changed = true
            }
            update.flightSettings?.let {
                flightSettings = it
                changed = true
            }
        }

        if (!changed) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (lastBroadcastAtMs == 0L || now - lastBroadcastAtMs >= broadcastIntervalMs) {
            lastBroadcastAtMs = now
            onSnapshot(
                TelemetrySnapshotLite(
                    gps = gps,
                    flightState = flightState,
                    flightSettings = flightSettings,
                    lastUpdatedAtMs = now,
                )
            )
        }
    }
}
