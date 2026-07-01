package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.FlightSettingsLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.definitions.common.MavParamType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatibilityParameterStoreTest {

    @Test
    fun resolvesParamsByIndexAndName() {
        val store = CompatibilityParameterStore(1u)

        val byIndex = store.resolve(0, "")
        val byName = store.resolve(-1, "RTL_ALT")

        assertNotNull(byIndex)
        assertEquals("SYSID_THISMAV", byIndex!!.name)
        assertNotNull(byName)
        assertEquals("RTL_ALT", byName!!.name)
    }

    @Test
    fun exposesMissionTotalFromProvider() {
        val store = CompatibilityParameterStore(1u, missionTotalProvider = { 7 })
        val param = store.resolve(-1, "MIS_TOTAL")!!

        assertEquals(7f, store.effectiveValue(param, snapshot()), 0.001f)
    }

    @Test
    fun rtlAltDefaultsToThirtyMetersWhenTelemetryIsUnavailable() {
        val store = CompatibilityParameterStore(1u)
        val param = store.resolve(-1, "RTL_ALT")!!

        assertEquals(3000f, store.effectiveValue(param, snapshot(returnHeightM = null)), 0.001f)
    }

    @Test
    fun rtlAltReadsLiveTelemetryAndParamSetOnlyChangesStoredFallback() {
        val store = CompatibilityParameterStore(1u)
        val param = store.resolve(-1, "RTL_ALT")!!

        assertEquals(5500f, store.effectiveValue(param, snapshot(returnHeightM = 55)), 0.001f)

        store.applySet("RTL_ALT", 8000f)

        assertEquals(8000f, param.value, 0.001f)
        assertEquals(5500f, store.effectiveValue(param, snapshot(returnHeightM = 55)), 0.001f)
        assertEquals(8000f, store.effectiveValue(param, snapshot(returnHeightM = null)), 0.001f)
    }

    @Test
    fun clampsRtlAltAndTracksPendingReturnHeightOnce() {
        val store = CompatibilityParameterStore(1u)

        val low = store.applySet("RTL_ALT", 999f)!!
        assertEquals(MavParamType.INT32, low.type)
        assertEquals(1000f, low.value, 0.001f)
        assertEquals(10, store.takePendingReturnHeightM())
        assertNull(store.takePendingReturnHeightM())

        val high = store.applySet("RTL_ALT", 12555f)!!
        assertEquals(12000f, high.value, 0.001f)
        assertEquals(120, store.takePendingReturnHeightM())
        assertNull(store.takePendingReturnHeightM())
    }

    @Test
    fun roundsIntegerParamsAndLeavesRealParams() {
        val store = CompatibilityParameterStore(1u)
        val rtlAlt = store.applySet("RTL_ALT", 1234.6f)
        val timeout = store.applySet("FS_GCS_TIMEOUT", 6.25f)

        assertEquals(MavParamType.INT32, rtlAlt!!.type)
        assertEquals(1200f, rtlAlt.value, 0.001f)
        assertEquals(MavParamType.REAL32, timeout!!.type)
        assertEquals(6.25f, timeout.value, 0.001f)
    }

    @Test
    fun exposesAllPythonParityParamsWithExpectedIndices() {
        val store = CompatibilityParameterStore(1u)
        val names = store.all().map { it.name }

        assertEquals(82, names.size)
        assertEquals(33, names.indexOf("AHRS_ORIENTATION"))
        assertEquals(34, names.indexOf("FENCE_ENABLE"))
        assertEquals(69, names.indexOf("PILOT_SPEED_UP"))
        assertEquals(81, names.indexOf("LOG_BITMASK"))

        listOf(
            "AHRS_ORIENTATION",
            "PILOT_SPEED_UP",
            "PILOT_SPEED_DN",
            "LAND_SPEED",
            "LOIT_SPEED",
            "ANGLE_MAX",
            "GPS_TYPE",
            "GPS_AUTO_BAUD",
            "AVOID_ENABLE",
            "AVOID_DO_LAND",
            "TERRAIN_ENABLE",
            "TERRAIN_QUERY",
            "RC_CH_COUNT",
            "LOG_BITMASK",
        ).forEach { name ->
            assertTrue("missing $name", names.contains(name))
        }
    }

    @Test
    fun currentValueExposesWpnavSpeed() {
        val store = CompatibilityParameterStore(1u)

        assertEquals(500f, store.currentValue("WPNAV_SPEED")!!, 0.001f)
    }

    @Test
    fun pendingReturnHeightCanBePeekedWithoutClearing() {
        val store = CompatibilityParameterStore(1u)

        store.applySet("RTL_ALT", 8000f)

        assertEquals(80, store.peekPendingReturnHeightM())
        assertEquals(80, store.peekPendingReturnHeightM())
        assertTrue(store.clearPendingReturnHeightM(80))
        assertNull(store.peekPendingReturnHeightM())
    }

    @Test
    fun ignoresUnknownParams() {
        val store = CompatibilityParameterStore(1u)

        assertNull(store.resolve(-1, "NO_SUCH_PARAM"))
        assertNull(store.applySet("NO_SUCH_PARAM", 1f))
    }

    private fun snapshot(returnHeightM: Int? = null): TelemetrySnapshotLite = TelemetrySnapshotLite(
        gps = null,
        flightState = null,
        flightSettings = returnHeightM?.let {
            FlightSettingsLite(
                limitHeightM = 120,
                limitDistanceM = 500,
                returnHeightM = it,
                beginnerMode = false,
            )
        },
        waypointHeadAck = null,
        waypointDataAck = null,
        waypointTaskAck = null,
        waypointProgress = null,
        lastUpdatedAtMs = 1L,
    )
}
