package com.atomlink.aoabridge.telemetry

import android.os.SystemClock

class TelemetryObserver(
    private val onSnapshot: (TelemetrySnapshotLite) -> Unit,
    private val broadcastIntervalMs: Long = 500,
) {
    private var gps: GpsTelemetryLite? = null
    private var geo: GeoTelemetryLite? = null
    private var battery: BatteryDataLite? = null
    private var flightState: FlightStateLite? = null
    private var flightSettings: FlightSettingsLite? = null
    private var waypointHeadAck: WaypointHeadAckLite? = null
    private var waypointDataAck: WaypointDataAckLite? = null
    private var waypointTaskAck: WaypointTaskAckLite? = null
    private var waypointProgress: WaypointProgressLite? = null
    private var remoteIdConfig: RemoteIdConfigLite? = null
    private var rcSticks: RCStickValuesLite? = null
    private var flightRevLog: FlightRevLogLite? = null
    private var gimbal: GimbalStateLite? = null
    private var lastBroadcastAtMs: Long = 0L

    fun reset() {
        gps = null
        geo = null
        flightState = null
        flightSettings = null
        waypointHeadAck = null
        waypointDataAck = null
        waypointTaskAck = null
        waypointProgress = null
        remoteIdConfig = null
        rcSticks = null
        flightRevLog = null
        gimbal = null
        lastBroadcastAtMs = 0L
    }

    fun onAoAFrame(outerType: Int, payload: ByteArray) {
        var changed = false
        InnerFrameParser.parse(outerType, payload) { update ->
            update.gps?.let {
                gps = it
                changed = true
            }
            update.geo?.let {
                geo = it
                changed = true
            }
            update.battery?.let {
                battery = it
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
            update.waypointHeadAck?.let {
                waypointHeadAck = it
                changed = true
            }
            update.waypointDataAck?.let {
                waypointDataAck = it
                changed = true
            }
            update.waypointTaskAck?.let {
                waypointTaskAck = it
                changed = true
            }
            update.waypointProgress?.let {
                waypointProgress = it
                changed = true
            }
            update.remoteIdConfig?.let {
                remoteIdConfig = it
                changed = true
            }
            update.rcSticks?.let {
                rcSticks = it
                changed = true
            }
            update.flightRevLog?.let {
                flightRevLog = it
                changed = true
            }
            update.gimbal?.let {
                gimbal = it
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
                    geo = geo,
                    battery = battery,
                    flightState = flightState,
                    flightSettings = flightSettings,
                    waypointHeadAck = waypointHeadAck,
                    waypointDataAck = waypointDataAck,
                    waypointTaskAck = waypointTaskAck,
                    waypointProgress = waypointProgress,
                    remoteIdConfig = remoteIdConfig,
                    rcSticks = rcSticks,
                    flightRevLog = flightRevLog,
                    gimbal = gimbal,
                    lastUpdatedAtMs = now,
                )
            )
        }
    }
}
