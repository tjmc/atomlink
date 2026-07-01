package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.FlightStateLite
import org.junit.Assert.*
import org.junit.Test

class VehicleStateTest {

    // -- custom_mode derivation --

    @Test
    fun `custom_mode emergency_stop returns BRAKE 17`() {
        val fs = flightState { emergencyStop = true }
        val state = deriveVehicleState(fs)
        assertEquals(17u, state.customModeInt)
        assertEquals(Phase.EMERGENCY, state.phase)
    }

    @Test
    fun `custom_mode landing returns LAND 9`() {
        val fs = flightState { landing = true; unlocked = true }
        val state = deriveVehicleState(fs)
        assertEquals(9u, state.customModeInt)
        assertEquals(Phase.LANDING, state.phase)
    }

    @Test
    fun `custom_mode returning_home returns RTL 6`() {
        val fs = flightState { returningHome = true; unlocked = true }
        val state = deriveVehicleState(fs)
        assertEquals(6u, state.customModeInt)
        assertEquals(Phase.RTL, state.phase)
    }

    @Test
    fun `custom_mode taking_off returns GUIDED 4`() {
        val fs = flightState { takingOff = true; unlocked = true }
        val state = deriveVehicleState(fs)
        assertEquals(4u, state.customModeInt)
        assertEquals(Phase.TAKING_OFF, state.phase)
    }

    @Test
    fun `custom_mode waypoint_mode with active mission returns AUTO 3`() {
        val fs = flightState { waypointMode = true; unlocked = true }
        val state = deriveVehicleState(fs, missionActive = true)
        assertEquals(3u, state.customModeInt)
    }

    @Test
    fun `custom_mode waypoint_mode without active mission still returns AUTO 3`() {
        val fs = flightState { waypointMode = true; unlocked = true; attitudeMode = "gps" }
        val state = deriveVehicleState(fs, missionActive = false)
        // waypointMode alone returns AUTO (RC-launched mission, etc.)
        assertEquals(3u, state.customModeInt)
    }

    @Test
    fun `custom_mode mission_active without waypoint_mode returns AUTO 3`() {
        val fs = flightState { waypointMode = false; unlocked = true; attitudeMode = "optical" }
        val state = deriveVehicleState(fs, missionActive = true)
        // missionActive alone returns AUTO (bridge-launched mission,
        // Potensic may not set waypointMode bit in telemetry)
        assertEquals(3u, state.customModeInt)
    }

    @Test
    fun `custom_mode disarmed waypoint_mode does not return AUTO`() {
        val fs = flightState { waypointMode = true; unlocked = false; attitudeMode = "gps" }
        val state = deriveVehicleState(fs, missionActive = false)
        assertEquals(0u, state.customModeInt)
    }

    @Test
    fun `custom_mode follow_mode returns GUIDED 4`() {
        val fs = flightState { followMode = true; unlocked = true }
        val state = deriveVehicleState(fs)
        assertEquals(4u, state.customModeInt)
    }

    @Test
    fun `custom_mode orbit_mode returns CIRCLE 7`() {
        val fs = flightState { orbitMode = true; unlocked = true }
        val state = deriveVehicleState(fs)
        assertEquals(7u, state.customModeInt)
    }

    @Test
    fun `custom_mode disarmed returns STABILIZE 0`() {
        val fs = flightState { unlocked = false }
        val state = deriveVehicleState(fs)
        assertEquals(0u, state.customModeInt)
        assertEquals(Phase.GROUNDED, state.phase)
    }

    @Test
    fun `custom_mode armed attitude_mode_attitude returns STABILIZE 0`() {
        val fs = flightState { unlocked = true; attitudeMode = "attitude" }
        val state = deriveVehicleState(fs)
        assertEquals(0u, state.customModeInt)
    }

    @Test
    fun `custom_mode armed attitude_mode_optical returns ALT_HOLD 2`() {
        val fs = flightState { unlocked = true; attitudeMode = "optical" }
        val state = deriveVehicleState(fs)
        assertEquals(2u, state.customModeInt)
    }

    @Test
    fun `custom_mode armed attitude_mode_gps returns LOITER 5`() {
        val fs = flightState { unlocked = true; attitudeMode = "gps" }
        val state = deriveVehicleState(fs)
        assertEquals(5u, state.customModeInt)
    }

    @Test
    fun `custom_mode null flight state returns STABILIZE 0`() {
        val state = deriveVehicleState(null)
        assertEquals(0u, state.customModeInt)
        assertEquals(Phase.GROUNDED, state.phase)
    }

    // -- Priority ordering --

    @Test
    fun `custom_mode emergency overrides landing`() {
        val fs = flightState { emergencyStop = true; landing = true }
        val state = deriveVehicleState(fs)
        assertEquals(17u, state.customModeInt) // BRAKE wins
    }

    @Test
    fun `custom_mode landing overrides returning_home`() {
        val fs = flightState { landing = true; returningHome = true }
        val state = deriveVehicleState(fs)
        assertEquals(9u, state.customModeInt) // LAND wins
    }

    @Test
    fun `custom_mode returning_home overrides taking_off`() {
        val fs = flightState { returningHome = true; takingOff = true }
        val state = deriveVehicleState(fs)
        assertEquals(6u, state.customModeInt) // RTL wins
    }

    // -- MAV_STATE derivation --

    @Test
    fun `mav_state emergency_stop returns CRITICAL 6`() {
        val fs = flightState { emergencyStop = true }
        val state = deriveVehicleState(fs)
        assertEquals(6.toUByte(), state.mavStateInt)
    }

    @Test
    fun `mav_state imu_preparing returns CALIBRATING 3`() {
        val fs = flightState { imuPreparing = true }
        val state = deriveVehicleState(fs)
        assertEquals(3.toUByte(), state.mavStateInt)
    }

    @Test
    fun `mav_state unlocked returns ACTIVE 5`() {
        val fs = flightState { unlocked = true }
        val state = deriveVehicleState(fs)
        assertEquals(5.toUByte(), state.mavStateInt)
    }

    @Test
    fun `mav_state not_unlocked returns STANDBY 4`() {
        val fs = flightState { unlocked = false }
        val state = deriveVehicleState(fs)
        assertEquals(4.toUByte(), state.mavStateInt)
    }

    @Test
    fun `mav_state null telemetry returns STANDBY 4`() {
        val state = deriveVehicleState(null)
        assertEquals(4.toUByte(), state.mavStateInt)
    }

    // -- Phase derivation --

    @Test
    fun `phase emergency`() {
        val fs = flightState { emergencyStop = true }
        assertEquals(Phase.EMERGENCY, deriveVehicleState(fs).phase)
    }

    @Test
    fun `phase rtl`() {
        val fs = flightState { returningHome = true; unlocked = true }
        assertEquals(Phase.RTL, deriveVehicleState(fs).phase)
    }

    @Test
    fun `phase airborne when flying`() {
        val fs = flightState { flying = true; unlocked = true }
        assertEquals(Phase.AIRBORNE, deriveVehicleState(fs).phase)
    }

    @Test
    fun `phase armed when unlocked but not flying`() {
        val fs = flightState { unlocked = true; flying = false }
        assertEquals(Phase.ARMED, deriveVehicleState(fs).phase)
    }

    @Test
    fun `phase grounded when not unlocked`() {
        val fs = flightState { unlocked = false }
        assertEquals(Phase.GROUNDED, deriveVehicleState(fs).phase)
    }

    // -- Control mode derivation --

    @Test
    fun `control_mode emergency`() {
        val fs = flightState { emergencyStop = true }
        assertEquals(ControlMode.EMERGENCY, deriveVehicleState(fs).controlMode)
    }

    @Test
    fun `control_mode rtl`() {
        val fs = flightState { returningHome = true; unlocked = true }
        assertEquals(ControlMode.RTL, deriveVehicleState(fs).controlMode)
    }

    @Test
    fun `control_mode mission when waypoint_mode and mission_active`() {
        val fs = flightState { waypointMode = true; unlocked = true }
        assertEquals(ControlMode.MISSION, deriveVehicleState(fs, missionActive = true).controlMode)
    }

    @Test
    fun `control_mode rc_override`() {
        val fs = flightState { unlocked = true }
        assertEquals(ControlMode.STICK_DIRECT, deriveVehicleState(fs, rcOverride = true).controlMode)
    }

    // -- Armed derivation --

    @Test
    fun `armed is true when unlocked`() {
        val fs = flightState { unlocked = true }
        assertTrue(deriveVehicleState(fs).armed)
    }

    @Test
    fun `armed is false when not unlocked`() {
        val fs = flightState { unlocked = false }
        assertFalse(deriveVehicleState(fs).armed)
    }

    @Test
    fun `armed is false when no telemetry`() {
        assertFalse(deriveVehicleState(null).armed)
    }

    // -- Helper --

    private fun flightState(block: FlightStateBuilder.() -> Unit): FlightStateLite {
        val b = FlightStateBuilder()
        b.block()
        return b.build()
    }

    private class FlightStateBuilder {
        var unlocked = false
        var flying = false
        var gpsDataReceived = false
        var rcConnected = false
        var indoor = true
        var attitudeMode = "gps"
        var speedMode = "low"
        var waypointMode = false
        var takingOff = false
        var cannotTakeoff = false
        var followMode = false
        var orbitMode = false
        var returningHome = false
        var landing = false
        var emergencyStop = false
        var mpuError = false
        var baroError = false
        var gpsWeak = false
        var imuPreparing = false

        fun build(): FlightStateLite = FlightStateLite(
            unlocked = unlocked,
            flying = flying,
            gpsDataReceived = gpsDataReceived,
            rcConnected = rcConnected,
            indoor = indoor,
            attitudeMode = attitudeMode,
            speedMode = speedMode,
            waypointMode = waypointMode,
            takingOff = takingOff,
            cannotTakeoff = cannotTakeoff,
            followMode = followMode,
            orbitMode = orbitMode,
            returningHome = returningHome,
            landing = landing,
            emergencyStop = emergencyStop,
            mpuError = mpuError,
            baroError = baroError,
            gpsWeak = gpsWeak,
            imuPreparing = imuPreparing,
        )
    }
}
