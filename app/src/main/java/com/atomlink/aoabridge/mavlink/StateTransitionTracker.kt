package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.FlightStateLite
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.definitions.common.Statustext
import com.divpundir.mavlink.definitions.common.MavSeverity

/**
 * Tracks previous flight-state and emits STATUSTEXT on edge transitions.
 *
 * Mirrors Python `tx.py:emit_state_transitions()`.
 * Rate-limited by the caller (attached to heartbeat at ~1 Hz).
 */
class StateTransitionTracker {

    // Previous state for edge detection
    private var prevTelemetryPresent = false
    private var prevArmed = false
    private var prevTakingOff = false
    private var prevLanding = false
    private var prevReturningHome = false
    private var prevEmergencyStop = false
    private var prevImuPreparing = false

    /**
     * Check for state transitions and return any STATUSTEXT messages to emit.
     *
     * Call this on each heartbeat cycle. Returns a list of (severity, text) pairs.
     */
    fun checkTransitions(flightState: FlightStateLite?): List<Pair<MavSeverity, String>> {
        val telemetryNow = flightState != null
        val transitions = mutableListOf<Pair<MavSeverity, String>>()

        // Telemetry lost / restored (one-shot per edge)
        if (!prevTelemetryPresent && telemetryNow) {
            transitions += MavSeverity.NOTICE to "Drone telemetry restored"
        } else if (prevTelemetryPresent && !telemetryNow) {
            transitions += MavSeverity.CRITICAL to "No drone telemetry - check drone power"
        }
        prevTelemetryPresent = telemetryNow

        if (flightState == null) return transitions

        val nowArmed = flightState.unlocked

        // Arm / disarm edge
        if (nowArmed && !prevArmed) {
            transitions += MavSeverity.NOTICE to "Motors armed"
        } else if (prevArmed && !nowArmed) {
            transitions += MavSeverity.NOTICE to "Motors disarmed"
        }

        // Takeoff edge
        if (flightState.takingOff && !prevTakingOff) {
            transitions += MavSeverity.INFO to "Takeoff"
        }

        // Landing edge
        if (flightState.landing && !prevLanding) {
            transitions += MavSeverity.WARNING to "Landing"
        }

        // Return-to-home edge
        if (flightState.returningHome && !prevReturningHome) {
            transitions += MavSeverity.WARNING to "Return to Home"
        }

        // Emergency stop edge
        if (flightState.emergencyStop && !prevEmergencyStop) {
            transitions += MavSeverity.EMERGENCY to "EMERGENCY STOP"
        }

        // IMU calibrated (prep ended) edge
        if (prevImuPreparing && !flightState.imuPreparing) {
            transitions += MavSeverity.INFO to "IMU calibrated"
        }

        // Update previous state
        prevArmed = nowArmed
        prevTakingOff = flightState.takingOff
        prevLanding = flightState.landing
        prevReturningHome = flightState.returningHome
        prevEmergencyStop = flightState.emergencyStop
        prevImuPreparing = flightState.imuPreparing

        return transitions
    }

    /**
     * Reset all tracked state (e.g., on connection close).
     */
    fun reset() {
        prevTelemetryPresent = false
        prevArmed = false
        prevTakingOff = false
        prevLanding = false
        prevReturningHome = false
        prevEmergencyStop = false
        prevImuPreparing = false
    }

    /**
     * Build a STATUSTEXT message from severity and text.
     */
    fun buildStatustext(severity: MavSeverity, text: String): Statustext {
        // STATUSTEXT.text is a fixed 50-char field; truncate (do not NUL-pad) so we
        // don't bake trailing NUL chars into the emitted string.
        return Statustext {
            this.severity = severity.wrap()
            this.text = if (text.length <= 50) text else text.substring(0, 50)
        }
    }
}
