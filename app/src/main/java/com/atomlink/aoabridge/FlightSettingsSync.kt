package com.atomlink.aoabridge

import com.atomlink.aoabridge.mavlink.CompatibilityParameterStore
import com.atomlink.aoabridge.mission.WaypointProtocol
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite

data class PendingFlightSettingsEnqueueResult(
    val returnHeightM: Int,
    val queued: Boolean,
)

internal fun tryEnqueuePendingFlightSettings(
    compatibilityParameters: CompatibilityParameterStore,
    snapshot: TelemetrySnapshotLite?,
    offer: (ByteArray, String) -> Boolean,
    logTx: ((ByteArray) -> Unit)? = null,
): PendingFlightSettingsEnqueueResult? {
    val returnHeightM = compatibilityParameters.peekPendingReturnHeightM() ?: return null
    val settings = snapshot?.flightSettings
    val frame = WaypointProtocol.buildFlightSettingsFrame(
        limitHeight = settings?.limitHeightM ?: 120,
        limitDistance = settings?.limitDistanceM ?: 500,
        returnHeight = returnHeightM,
        beginnerMode = settings?.beginnerMode ?: false,
        rockerMode = settings?.rockerMode ?: 0,
        lostAction = settings?.lostAction ?: 0,
        speedMode = settings?.speedMode ?: 1,
    )
    val queued = offer(frame, "flight_settings")
    if (queued) {
        compatibilityParameters.clearPendingReturnHeightM(returnHeightM)
        logTx?.invoke(frame)
    }
    return PendingFlightSettingsEnqueueResult(returnHeightM = returnHeightM, queued = queued)
}
