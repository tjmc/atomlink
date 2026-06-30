package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.connection.udp.UdpServerMavConnection
import com.divpundir.mavlink.definitions.ardupilotmega.ArdupilotmegaDialect
import org.junit.Assert.*
import org.junit.Test

class TelemetrySchedulerTest {

    private fun dummySnapshot(): TelemetrySnapshotLite {
        return TelemetrySnapshotLite(
            gps = null,
            flightState = null,
            flightSettings = null,
            waypointHeadAck = null,
            waypointDataAck = null,
            waypointTaskAck = null,
            waypointProgress = null,
            remoteIdConfig = null,
            lastUpdatedAtMs = System.currentTimeMillis(),
        )
    }

    @Test
    fun `emitter fires on first tick`() {
        val scheduler = TelemetryScheduler()
        var fired = false
        scheduler.register("test", 100) { _, _ -> fired = true }
        scheduler.tick(0L, mockConnection(), dummySnapshot())
        assertTrue(fired)
    }

    @Test
    fun `emitter is rate-limited`() {
        val scheduler = TelemetryScheduler()
        var count = 0
        scheduler.register("test", 500) { _, _ -> count++ }
        scheduler.tick(0L, mockConnection(), dummySnapshot())
        scheduler.tick(100L, mockConnection(), dummySnapshot())
        scheduler.tick(200L, mockConnection(), dummySnapshot())
        assertEquals(1, count)
        scheduler.tick(500L, mockConnection(), dummySnapshot())
        assertEquals(2, count)
    }

    @Test
    fun `guard prevents emission`() {
        val scheduler = TelemetryScheduler()
        var fired = false
        scheduler.register("test", 100, guard = { false }) { _, _ -> fired = true }
        scheduler.tick(0L, mockConnection(), dummySnapshot())
        assertFalse(fired)
    }

    @Test
    fun `guard allows emission when true`() {
        val scheduler = TelemetryScheduler()
        var fired = false
        scheduler.register("test", 100, guard = { true }) { _, _ -> fired = true }
        scheduler.tick(0L, mockConnection(), dummySnapshot())
        assertTrue(fired)
    }

    @Test
    fun `reset allows re-emission`() {
        val scheduler = TelemetryScheduler()
        var count = 0
        scheduler.register("test", 500) { _, _ -> count++ }
        scheduler.tick(0L, mockConnection(), dummySnapshot())
        assertEquals(1, count)
        // After reset, lastEmitMs is reset to -MAX_VALUE, so next tick fires immediately
        scheduler.reset()
        scheduler.tick(0L, mockConnection(), dummySnapshot())
        assertEquals(2, count)
    }

    @Test
    fun `emitter exception does not kill scheduler`() {
        val scheduler = TelemetryScheduler()
        var goodFired = false
        scheduler.register("bad", 100) { _, _ -> throw RuntimeException("boom") }
        scheduler.register("good", 100) { _, _ -> goodFired = true }
        scheduler.tick(0L, mockConnection(), dummySnapshot())
        assertTrue(goodFired)
    }

    @Test
    fun `emitter fires on first tick with realistic wall-clock time`() {
        // Regression: a large sentinel last-emit value used to overflow Long
        // subtraction with real System.currentTimeMillis() and skip forever.
        val scheduler = TelemetryScheduler()
        var fired = false
        scheduler.register("test", 200) { _, _ -> fired = true }
        scheduler.tick(System.currentTimeMillis(), mockConnection(), dummySnapshot())
        assertTrue(fired)
    }

    @Test
    fun `rate-limiting works with realistic wall-clock time`() {
        val scheduler = TelemetryScheduler()
        var count = 0
        val t0 = System.currentTimeMillis()
        scheduler.register("test", 500) { _, _ -> count++ }
        scheduler.tick(t0, mockConnection(), dummySnapshot())
        scheduler.tick(t0 + 100, mockConnection(), dummySnapshot())
        assertEquals(1, count)
        scheduler.tick(t0 + 500, mockConnection(), dummySnapshot())
        assertEquals(2, count)
    }

    @Test
    fun `multiple emitters fire independently`() {
        val scheduler = TelemetryScheduler()
        var a = 0
        var b = 0
        scheduler.register("a", 100) { _, _ -> a++ }
        scheduler.register("b", 200) { _, _ -> b++ }
        scheduler.tick(0L, mockConnection(), dummySnapshot())
        assertEquals(1, a)
        assertEquals(1, b)
        scheduler.tick(150L, mockConnection(), dummySnapshot())
        assertEquals(2, a)
        assertEquals(1, b)
        scheduler.tick(300L, mockConnection(), dummySnapshot())
        assertEquals(3, a)
        assertEquals(2, b)
    }

    // Use a real UDP connection on a random port (no peer). The scheduler only
    // exercises scheduling logic; any send errors are swallowed by the scheduler.
    private fun mockConnection() = UdpServerMavConnection(0, ArdupilotmegaDialect)
}
