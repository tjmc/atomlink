package com.atomlink.aoabridge

import com.atomlink.aoabridge.mavlink.CompatibilityParameterStore
import com.atomlink.aoabridge.telemetry.FlightSettingsLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlightSettingsSyncTest {

    @Test
    fun failedEnqueuePreservesPendingReturnHeightForRetry() {
        val store = CompatibilityParameterStore(1u)
        store.applySet("RTL_ALT", 8000f)

        val failed = tryEnqueuePendingFlightSettings(
            compatibilityParameters = store,
            snapshot = snapshot(returnHeightM = 55),
            offer = { _, _ -> false },
        )

        assertNotNull(failed)
        assertFalse(failed!!.queued)
        assertEquals(80, failed.returnHeightM)
        assertEquals(80, store.peekPendingReturnHeightM())

        val sentFrames = mutableListOf<ByteArray>()
        val retried = tryEnqueuePendingFlightSettings(
            compatibilityParameters = store,
            snapshot = snapshot(returnHeightM = 55),
            offer = { frame, source ->
                assertEquals("flight_settings", source)
                sentFrames += frame
                true
            },
        )

        assertNotNull(retried)
        assertTrue(retried!!.queued)
        assertEquals(80, retried.returnHeightM)
        assertNull(store.peekPendingReturnHeightM())
        assertEquals(1, sentFrames.size)
    }

    @Test
    fun successfulEnqueueUsesTelemetryBackedFlightSettingsFields() {
        val store = CompatibilityParameterStore(1u)
        store.applySet("RTL_ALT", 8000f)

        var sentFrame: ByteArray? = null
        val result = tryEnqueuePendingFlightSettings(
            compatibilityParameters = store,
            snapshot = snapshot(
                limitHeightM = 77,
                limitDistanceM = 444,
                returnHeightM = 33,
                beginnerMode = true,
                rockerMode = 2,
                lostAction = 3,
                speedMode = 2,
            ),
            offer = { frame, _ ->
                sentFrame = frame
                true
            },
        )

        assertNotNull(result)
        assertTrue(result!!.queued)
        assertEquals(
            "fffd140001030100004d00bc0150000102030200000000b5",
            sentFrame!!.joinToString("") { "%02x".format(it.toInt() and 0xFF) },
        )
    }

    private fun snapshot(
        limitHeightM: Int = 120,
        limitDistanceM: Int = 500,
        returnHeightM: Int = 120,
        beginnerMode: Boolean = false,
        rockerMode: Int = 0,
        lostAction: Int = 0,
        speedMode: Int = 1,
    ): TelemetrySnapshotLite = TelemetrySnapshotLite(
        gps = null,
        flightState = null,
        flightSettings = FlightSettingsLite(
            limitHeightM = limitHeightM,
            limitDistanceM = limitDistanceM,
            returnHeightM = returnHeightM,
            beginnerMode = beginnerMode,
            rockerMode = rockerMode,
            lostAction = lostAction,
            speedMode = speedMode,
        ),
        waypointHeadAck = null,
        waypointDataAck = null,
        waypointTaskAck = null,
        waypointProgress = null,
        lastUpdatedAtMs = 1L,
    )
}
