package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.connection.MavConnection

/**
 * Rate-limited telemetry emitter registry.
 *
 * Mirrors Python `bridge/scheduler.py:TelemetryScheduler`.
 * Each emitter declares an interval and optional guard predicate;
 * `tick()` fires all due emitters on each heartbeat cycle.
 */
class TelemetryScheduler {

    private data class ScheduledEmitter(
        val name: String,
        val intervalMs: Long,
        val callback: (MavConnection, TelemetrySnapshotLite) -> Unit,
        val guard: ((TelemetrySnapshotLite) -> Boolean)? = null,
    ) {
        // null = never emitted yet; first due tick always fires. Using a nullable
        // sentinel (not a large negative Long) avoids 64-bit overflow when
        // subtracting from a real System.currentTimeMillis() value.
        var lastEmitMs: Long? = null
    }

    private val emitters = mutableListOf<ScheduledEmitter>()

    /**
     * Register a new telemetry emitter.
     *
     * @param name Human-readable name for logging.
     * @param intervalMs Minimum interval between emissions (ms).
     * @param guard Optional predicate; if false the emitter is skipped even when due.
     * @param callback Called with (connection, snapshot) when due.
     */
    fun register(
        name: String,
        intervalMs: Long,
        guard: ((TelemetrySnapshotLite) -> Boolean)? = null,
        callback: (MavConnection, TelemetrySnapshotLite) -> Unit,
    ) {
        emitters.add(ScheduledEmitter(name, intervalMs, callback, guard))
    }

    /**
     * Fire all due emitters for the current tick.
     *
     * @param nowMs Current monotonic time (ms).
     * @param connection Active MAVLink connection.
     * @param snapshot Current telemetry snapshot.
     */
    fun tick(nowMs: Long, connection: MavConnection, snapshot: TelemetrySnapshotLite) {
        for (emitter in emitters) {
            val last = emitter.lastEmitMs
            if (last != null && nowMs - last < emitter.intervalMs) continue
            if (emitter.guard != null && !emitter.guard(snapshot)) continue
            try {
                emitter.callback(connection, snapshot)
            } catch (e: Exception) {
                // Swallow per-emitter errors so one bad message doesn't kill the heartbeat loop.
            }
            emitter.lastEmitMs = nowMs
        }
    }

    /**
     * Reset all last_emit timestamps (e.g., on connection close).
     */
    fun reset() {
        for (emitter in emitters) {
            emitter.lastEmitMs = null
        }
    }
}
