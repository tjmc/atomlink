package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.FlightStateLite
import org.junit.Assert.*
import org.junit.Test

class StateTransitionTrackerTest {

    @Test
    fun `telemetry restored emits NOTICE`() {
        val tracker = StateTransitionTracker()
        // First call: no telemetry → telemetry
        val transitions = tracker.checkTransitions(
            FlightStateLite(false, false, false, false, true, "gps", "low")
        )
        assertEquals(1, transitions.size)
        assertEquals("Drone telemetry restored", transitions[0].second)
    }

    @Test
    fun `telemetry lost emits CRITICAL`() {
        val tracker = StateTransitionTracker()
        // First: telemetry present
        tracker.checkTransitions(
            FlightStateLite(false, false, false, false, true, "gps", "low")
        )
        // Second: telemetry lost
        val transitions = tracker.checkTransitions(null)
        assertEquals(1, transitions.size)
        assertEquals("No drone telemetry - check drone power", transitions[0].second)
    }

    @Test
    fun `arm transition emits NOTICE`() {
        val tracker = StateTransitionTracker()
        // Prime: telemetry present, not armed
        tracker.checkTransitions(
            FlightStateLite(unlocked = false, flying = false, gpsDataReceived = false,
                rcConnected = false, indoor = true, attitudeMode = "gps", speedMode = "low")
        )
        // Transition: armed
        val transitions = tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = false, gpsDataReceived = false,
                rcConnected = false, indoor = true, attitudeMode = "gps", speedMode = "low")
        )
        assertTrue(transitions.any { it.second == "Motors armed" })
    }

    @Test
    fun `disarm transition emits NOTICE`() {
        val tracker = StateTransitionTracker()
        // Prime: armed
        tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = false, gpsDataReceived = false,
                rcConnected = false, indoor = true, attitudeMode = "gps", speedMode = "low")
        )
        // Transition: disarmed
        val transitions = tracker.checkTransitions(
            FlightStateLite(unlocked = false, flying = false, gpsDataReceived = false,
                rcConnected = false, indoor = true, attitudeMode = "gps", speedMode = "low")
        )
        assertTrue(transitions.any { it.second == "Motors disarmed" })
    }

    @Test
    fun `takeoff transition emits INFO`() {
        val tracker = StateTransitionTracker()
        tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = false, takingOff = false,
                gpsDataReceived = false, rcConnected = false, indoor = true, attitudeMode = "gps", speedMode = "low")
        )
        val transitions = tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, takingOff = true,
                gpsDataReceived = true, rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        assertTrue(transitions.any { it.second == "Takeoff" })
    }

    @Test
    fun `landing transition emits WARNING`() {
        val tracker = StateTransitionTracker()
        tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, landing = false,
                gpsDataReceived = true, rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        val transitions = tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, landing = true,
                gpsDataReceived = true, rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        assertTrue(transitions.any { it.second == "Landing" })
    }

    @Test
    fun `rth transition emits WARNING`() {
        val tracker = StateTransitionTracker()
        tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, returningHome = false,
                gpsDataReceived = true, rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        val transitions = tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, returningHome = true,
                gpsDataReceived = true, rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        assertTrue(transitions.any { it.second == "Return to Home" })
    }

    @Test
    fun `emergency transition emits EMERGENCY`() {
        val tracker = StateTransitionTracker()
        tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, emergencyStop = false,
                gpsDataReceived = true, rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        val transitions = tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, emergencyStop = true,
                gpsDataReceived = true, rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        assertTrue(transitions.any { it.second == "EMERGENCY STOP" })
    }

    @Test
    fun `no transition emits no messages`() {
        val tracker = StateTransitionTracker()
        // Prime
        tracker.checkTransitions(
            FlightStateLite(unlocked = false, flying = false, gpsDataReceived = false,
                rcConnected = false, indoor = true, attitudeMode = "gps", speedMode = "low")
        )
        // Same state again
        val transitions = tracker.checkTransitions(
            FlightStateLite(unlocked = false, flying = false, gpsDataReceived = false,
                rcConnected = false, indoor = true, attitudeMode = "gps", speedMode = "low")
        )
        // Only telemetry restored from first call, second call should be empty
        assertEquals(0, transitions.size)
    }

    @Test
    fun `reset clears all tracked state`() {
        val tracker = StateTransitionTracker()
        tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, gpsDataReceived = true,
                rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        tracker.reset()
        // After reset, telemetry should appear as "restored"
        val transitions = tracker.checkTransitions(
            FlightStateLite(unlocked = true, flying = true, gpsDataReceived = true,
                rcConnected = false, indoor = false, attitudeMode = "gps", speedMode = "low")
        )
        assertTrue(transitions.any { it.second == "Drone telemetry restored" })
        assertTrue(transitions.any { it.second == "Motors armed" })
    }
}
