package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.definitions.common.MavParamType
import kotlin.math.roundToInt

data class CompatibilityParam(
    val name: String,
    var value: Float,
    val type: MavParamType,
    val index: Int,
    val writable: Boolean = true,
)

class CompatibilityParameterStore(
    private val systemId: UByte,
    private val missionTotalProvider: () -> Int = { 0 },
) {
    private var pendingReturnHeightM: Int? = null

    private val params: List<CompatibilityParam> = listOf(
        Triple("SYSID_THISMAV", systemId.toFloat(), MavParamType.INT32),
        Triple("SYSID_MYGCS", 255f, MavParamType.INT32),
        Triple("FRAME_CLASS", 1f, MavParamType.INT32),
        Triple("FRAME_TYPE", 1f, MavParamType.INT32),
        Triple("RCMAP_ROLL", 1f, MavParamType.INT32),
        Triple("RCMAP_PITCH", 2f, MavParamType.INT32),
        Triple("RCMAP_THROTTLE", 3f, MavParamType.INT32),
        Triple("RCMAP_YAW", 4f, MavParamType.INT32),
        Triple("RC1_MIN", 1000f, MavParamType.INT32),
        Triple("RC1_MAX", 2000f, MavParamType.INT32),
        Triple("RC1_TRIM", 1500f, MavParamType.INT32),
        Triple("RC2_MIN", 1000f, MavParamType.INT32),
        Triple("RC2_MAX", 2000f, MavParamType.INT32),
        Triple("RC2_TRIM", 1500f, MavParamType.INT32),
        Triple("RC3_MIN", 1000f, MavParamType.INT32),
        Triple("RC3_MAX", 2000f, MavParamType.INT32),
        Triple("RC3_TRIM", 1500f, MavParamType.INT32),
        Triple("RC4_MIN", 1000f, MavParamType.INT32),
        Triple("RC4_MAX", 2000f, MavParamType.INT32),
        Triple("RC4_TRIM", 1500f, MavParamType.INT32),
        Triple("FLTMODE_CH", 5f, MavParamType.INT32),
        Triple("FLTMODE1", 0f, MavParamType.INT32),
        Triple("FLTMODE2", 5f, MavParamType.INT32),
        Triple("FLTMODE3", 3f, MavParamType.INT32),
        Triple("FLTMODE4", 6f, MavParamType.INT32),
        Triple("FLTMODE5", 9f, MavParamType.INT32),
        Triple("FLTMODE6", 4f, MavParamType.INT32),
        Triple("ARMING_CHECK", 0f, MavParamType.INT32),
        Triple("FS_OPTIONS", 0f, MavParamType.INT32),
        Triple("FS_GCS_TIMEOUT", 5f, MavParamType.REAL32),
        Triple("FS_GCS_ENABLE", 1f, MavParamType.INT32),
        Triple("RTL_ALT", 12000f, MavParamType.INT32),
        Triple("RTL_ALT_FINAL", 0f, MavParamType.INT32),
        Triple("AHRS_ORIENTATION", 0f, MavParamType.INT32),
        Triple("FENCE_ENABLE", 0f, MavParamType.INT32),
        Triple("FENCE_TYPE", 0f, MavParamType.INT32),
        Triple("FENCE_ACTION", 1f, MavParamType.INT32),
        Triple("FENCE_ALT_MAX", 100f, MavParamType.REAL32),
        Triple("FENCE_RADIUS", 300f, MavParamType.REAL32),
        Triple("WPNAV_SPEED", 500f, MavParamType.REAL32),
        Triple("WPNAV_SPEED_UP", 250f, MavParamType.REAL32),
        Triple("WPNAV_SPEED_DN", 150f, MavParamType.REAL32),
        Triple("WPNAV_RADIUS", 200f, MavParamType.REAL32),
        Triple("MIS_TOTAL", 0f, MavParamType.INT32),
        Triple("COMPASS_AUTODEC", 1f, MavParamType.INT32),
        Triple("COMPASS_DEC", 0f, MavParamType.REAL32),
        Triple("COMPASS_DEV_ID", 0f, MavParamType.INT32),
        Triple("COMPASS_DEV_ID2", 0f, MavParamType.INT32),
        Triple("COMPASS_DEV_ID3", 0f, MavParamType.INT32),
        Triple("INS_ACCOFFS_X", 0.01f, MavParamType.REAL32),
        Triple("INS_ACCOFFS_Y", -0.02f, MavParamType.REAL32),
        Triple("INS_ACCOFFS_Z", 0.03f, MavParamType.REAL32),
        Triple("INS_ACCEL_FILTER", 20f, MavParamType.REAL32),
        Triple("INS_GYRO_FILTER", 20f, MavParamType.REAL32),
        Triple("COMPASS_OFS_X", 12f, MavParamType.REAL32),
        Triple("COMPASS_OFS_Y", -8f, MavParamType.REAL32),
        Triple("COMPASS_OFS_Z", 5f, MavParamType.REAL32),
        Triple("COMPASS_OFS2_X", 0f, MavParamType.REAL32),
        Triple("COMPASS_OFS2_Y", 0f, MavParamType.REAL32),
        Triple("COMPASS_OFS2_Z", 0f, MavParamType.REAL32),
        Triple("COMPASS_OFS3_X", 0f, MavParamType.REAL32),
        Triple("COMPASS_OFS3_Y", 0f, MavParamType.REAL32),
        Triple("COMPASS_OFS3_Z", 0f, MavParamType.REAL32),
        Triple("BATT_MONITOR", 4f, MavParamType.INT32),
        Triple("BATT_CAPACITY", 1300f, MavParamType.REAL32),
        Triple("BATT_LOW_VOLT", 3.5f, MavParamType.REAL32),
        Triple("BATT_CRT_VOLT", 3.3f, MavParamType.REAL32),
        Triple("BATT_LOW_MAH", 0f, MavParamType.INT32),
        Triple("BATT_CRT_MAH", 0f, MavParamType.INT32),
        Triple("PILOT_SPEED_UP", 250f, MavParamType.REAL32),
        Triple("PILOT_SPEED_DN", 0f, MavParamType.REAL32),
        Triple("LAND_SPEED", 50f, MavParamType.REAL32),
        Triple("LOIT_SPEED", 500f, MavParamType.REAL32),
        Triple("ANGLE_MAX", 3000f, MavParamType.INT32),
        Triple("GPS_TYPE", 1f, MavParamType.INT32),
        Triple("GPS_AUTO_BAUD", 1f, MavParamType.INT32),
        Triple("AVOID_ENABLE", 0f, MavParamType.INT32),
        Triple("AVOID_DO_LAND", 0f, MavParamType.INT32),
        Triple("TERRAIN_ENABLE", 0f, MavParamType.INT32),
        Triple("TERRAIN_QUERY", 0f, MavParamType.INT32),
        Triple("RC_CH_COUNT", 6f, MavParamType.INT32),
        Triple("LOG_BITMASK", 176126f, MavParamType.INT32),
    ).mapIndexed { index, (name, value, type) ->
        CompatibilityParam(
            name = name,
            value = value,
            type = type,
            index = index,
            writable = name !in setOf("SYSID_THISMAV", "MIS_TOTAL"),
        )
    }

    private val paramsByName: Map<String, CompatibilityParam> = params.associateBy { it.name }

    fun all(): List<CompatibilityParam> = params

    @Synchronized
    fun resolve(paramIndex: Int, paramId: String): CompatibilityParam? {
        if (paramIndex in params.indices) {
            return params[paramIndex]
        }
        val normalized = normalizeParamId(paramId)
        if (normalized.isEmpty()) {
            return null
        }
        return paramsByName[normalized]
    }

    @Synchronized
    fun effectiveValue(param: CompatibilityParam, snapshot: TelemetrySnapshotLite?): Float = when (param.name) {
        "MIS_TOTAL" -> missionTotalProvider().toFloat()
        "RTL_ALT" -> snapshot?.flightSettings?.returnHeightM?.times(100f) ?: param.value
        else -> param.value
    }

    @Synchronized
    fun currentValue(paramId: String, snapshot: TelemetrySnapshotLite? = null): Float? {
        val normalized = normalizeParamId(paramId)
        val param = paramsByName[normalized] ?: return null
        return effectiveValue(param, snapshot)
    }

    @Synchronized
    fun applySet(paramId: String, value: Float): CompatibilityParam? {
        val normalized = normalizeParamId(paramId)
        val param = paramsByName[normalized] ?: return null
        if (!param.writable) {
            return param
        }
        param.value = if (param.name == "RTL_ALT") {
            val cm = coerceValue(value, param.type)
            val meters = (cm / 100.0f).roundToInt().coerceIn(10, 120)
            pendingReturnHeightM = meters
            meters * 100.0f
        } else {
            coerceValue(value, param.type)
        }
        return param
    }

    @Synchronized
    fun peekPendingReturnHeightM(): Int? = pendingReturnHeightM

    @Synchronized
    fun clearPendingReturnHeightM(expectedMeters: Int? = null): Boolean {
        val pending = pendingReturnHeightM ?: return false
        if (expectedMeters != null && pending != expectedMeters) {
            return false
        }
        pendingReturnHeightM = null
        return true
    }

    @Synchronized
    fun takePendingReturnHeightM(): Int? {
        val pending = pendingReturnHeightM
        pendingReturnHeightM = null
        return pending
    }

    companion object {
        fun normalizeParamId(paramId: String): String = paramId.substringBefore('\u0000').trim()

        fun coerceValue(value: Float, type: MavParamType): Float = when (type) {
            MavParamType.REAL32, MavParamType.REAL64 -> value
            else -> value.roundToInt().toFloat()
        }
    }
}
