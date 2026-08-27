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
    private var flightStateUpdatedAtMs: Long = 0L
    private var flightSettings: FlightSettingsLite? = null
    private var flightSettingsUpdatedAtMs: Long = 0L
    private var waypointHeadAck: WaypointHeadAckLite? = null
    private var waypointDataAck: WaypointDataAckLite? = null
    private var waypointTaskAck: WaypointTaskAckLite? = null
    private var waypointTaskAckUpdatedAtMs: Long = 0L
    private var waypointProgress: WaypointProgressLite? = null
    private var waypointProgressUpdatedAtMs: Long = 0L
    private var remoteIdConfig: RemoteIdConfigLite? = null
    private var cameraModeStatus: CameraModeStatusLite? = null
    private var pendingCameraRecordState: Boolean? = null
    private var rcSticks: RCStickValuesLite? = null
    private var flightRevLog: FlightRevLogLite? = null
    private var homePoint: HomePointLite? = null
    private var noFlyZone: NoFlyZoneLite? = null
    private var rcBindResult: RcBindResultLite? = null
    private var fpvStatus: FpvStatusLite? = null
    private var emptyMarker: EmptyMarkerLite? = null
    private var fpvLinkDebug: FpvLinkDebugLite? = null
    private var fpvFreqParams: FpvFreqParamsLite? = null
    private var gimbal: GimbalStateLite? = null
    private var cameraThermal: CameraThermalLite? = null
    private var lastBroadcastAtMs: Long = 0L

    fun reset() {
        InnerFrameParser.resetDebugState()
        gps = null
        geo = null
        battery = null
        flightState = null
        flightStateUpdatedAtMs = 0L
        flightSettings = null
        flightSettingsUpdatedAtMs = 0L
        waypointHeadAck = null
        waypointDataAck = null
        waypointTaskAck = null
        waypointTaskAckUpdatedAtMs = 0L
        waypointProgress = null
        waypointProgressUpdatedAtMs = 0L
        remoteIdConfig = null
        cameraModeStatus = null
        pendingCameraRecordState = null
        rcSticks = null
        flightRevLog = null
        homePoint = null
        noFlyZone = null
        rcBindResult = null
        fpvStatus = null
        emptyMarker = null
        fpvLinkDebug = null
        fpvFreqParams = null
        gimbal = null
        cameraThermal = null
        lastBroadcastAtMs = 0L
    }

    fun onAoAFrame(outerType: Int, payload: ByteArray) {
        var changed = false
        val frameUpdatedAtMs = SystemClock.elapsedRealtime()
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
                flightStateUpdatedAtMs = frameUpdatedAtMs
                changed = true
            }
            update.flightSettings?.let {
                flightSettings = it
                flightSettingsUpdatedAtMs = frameUpdatedAtMs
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
                waypointTaskAckUpdatedAtMs = frameUpdatedAtMs
                changed = true
            }
            update.waypointProgress?.let {
                waypointProgress = it
                waypointProgressUpdatedAtMs = frameUpdatedAtMs
                changed = true
            }
            update.remoteIdConfig?.let {
                remoteIdConfig = it
                changed = true
            }
            update.cameraModeStatus?.let {
                cameraModeStatus = it
                changed = true
            }
            update.cameraRecordState?.let {
                pendingCameraRecordState = it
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
            update.homePoint?.let {
                homePoint = it
                changed = true
            }
            update.noFlyZone?.let {
                noFlyZone = it
                changed = true
            }
            update.rcBindResult?.let {
                rcBindResult = it
                changed = true
            }
            update.fpvStatus?.let {
                fpvStatus = it
                changed = true
            }
            update.emptyMarker?.let {
                emptyMarker = it
                changed = true
            }
            update.fpvLinkDebug?.let {
                fpvLinkDebug = it
                changed = true
            }
            update.fpvFreqParams?.let {
                fpvFreqParams = it
                changed = true
            }
            update.gimbal?.let {
                gimbal = it
                changed = true
            }
            update.cameraThermal?.let {
                cameraThermal = it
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
                    cameraModeStatus = cameraModeStatus,
                    cameraRecordState = pendingCameraRecordState,
                    rcSticks = rcSticks,
                    flightRevLog = flightRevLog,
                    homePoint = homePoint,
                    noFlyZone = noFlyZone,
                    rcBindResult = rcBindResult,
                    fpvStatus = fpvStatus,
                    emptyMarker = emptyMarker,
                    fpvLinkDebug = fpvLinkDebug,
                    fpvFreqParams = fpvFreqParams,
                    gimbal = gimbal,
                    cameraThermal = cameraThermal,
                    flightStateUpdatedAtMs = flightStateUpdatedAtMs,
                    flightSettingsUpdatedAtMs = flightSettingsUpdatedAtMs,
                    waypointTaskAckUpdatedAtMs = waypointTaskAckUpdatedAtMs,
                    waypointProgressUpdatedAtMs = waypointProgressUpdatedAtMs,
                    lastUpdatedAtMs = now,
                )
            )
            pendingCameraRecordState = null
        }
    }
}
