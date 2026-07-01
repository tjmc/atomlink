package com.atomlink.aoabridge.mavlink

import com.atomlink.aoabridge.telemetry.FlightStateLite

/**
 * Normalized vehicle state derived from Potensic telemetry.
 *
 * Mirrors Python `vehicle_state.py:derive_vehicle_state()`.
 * All MAVLink emission and command gating should read from this object
 * rather than raw FlightStateLite fields.
 */
data class VehicleState(
    /** High-level vehicle phase. */
    val phase: Phase,
    /** What controls the vehicle's flight path. */
    val controlMode: ControlMode,
    /** True when motors are unlocked. */
    val armed: Boolean,
    /** Bitwise custom_mode integer for HEARTBEAT (ArduPilot COPTER_MODE). */
    val customModeInt: UInt,
    /** MAV_STATE integer for HEARTBEAT. */
    val mavStateInt: UByte,
)

/**
 * High-level vehicle phase derived from raw telemetry flags.
 * Mirrors Python `vehicle_state.py:Phase`.
 */
enum class Phase {
    GROUNDED,
    ARMED,
    TAKING_OFF,
    AIRBORNE,
    RTL,
    LANDING,
    EMERGENCY,
}

/**
 * What is currently controlling the vehicle's flight path.
 * Mirrors Python `vehicle_state.py:ControlMode`.
 */
enum class ControlMode {
    STICK_DIRECT,
    STICK_VELOCITY,
    MISSION,
    RTL,
    LANDING,
    EMERGENCY,
}

/**
 * Derive normalized vehicle state from telemetry snapshot.
 *
 * Mirrors Python `vehicle_state.py:derive_vehicle_state()`.
 *
 * @param flightState Parsed flight state from telemetry (null if no telemetry).
 * @param missionActive True when a waypoint mission is running.
 * @param rcOverride True when RC sticks are streaming (Mode 2).
 */
fun deriveVehicleState(
    flightState: FlightStateLite?,
    missionActive: Boolean = false,
    rcOverride: Boolean = false,
): VehicleState {
    val unlocked = flightState?.unlocked == true
    val takingOff = flightState?.takingOff == true
    val landing = flightState?.landing == true
    val returningHome = flightState?.returningHome == true
    val emergencyStop = flightState?.emergencyStop == true
    val waypointMode = flightState?.waypointMode == true
    val followMode = flightState?.followMode == true
    val orbitMode = flightState?.orbitMode == true
    val imuPreparing = flightState?.imuPreparing == true
    val flying = flightState?.flying == true
    val attitudeMode = flightState?.attitudeMode ?: "gps"

    // -- Derive phase (priority order) --
    val phase = when {
        emergencyStop -> Phase.EMERGENCY
        landing -> Phase.LANDING
        returningHome -> Phase.RTL
        takingOff -> Phase.TAKING_OFF
        flying -> Phase.AIRBORNE
        unlocked -> Phase.ARMED
        else -> Phase.GROUNDED
    }

    // -- Derive control mode --
    val controlMode = when {
        emergencyStop -> ControlMode.EMERGENCY
        landing -> ControlMode.LANDING
        returningHome -> ControlMode.RTL
        missionActive && waypointMode -> ControlMode.MISSION
        followMode -> ControlMode.STICK_VELOCITY
        orbitMode -> ControlMode.STICK_VELOCITY
        rcOverride -> ControlMode.STICK_DIRECT
        else -> ControlMode.STICK_VELOCITY
    }

    // -- Derive ArduPilot custom_mode integer --
    val customModeInt = toCustomMode(
        phase = phase,
        followMode = followMode,
        orbitMode = orbitMode,
        unlocked = unlocked,
        attitudeMode = attitudeMode,
        missionActive = missionActive,
        waypointMode = waypointMode,
    )

    // -- Derive MAV_STATE integer --
    val mavStateInt = toMavState(
        phase = phase,
        emergencyStop = emergencyStop,
        imuPreparing = imuPreparing,
        unlocked = unlocked,
        telemetryPresent = flightState != null,
    )

    return VehicleState(
        phase = phase,
        controlMode = controlMode,
        armed = unlocked,
        customModeInt = customModeInt,
        mavStateInt = mavStateInt,
    )
}

/**
 * Map derived state to ArduPilot COPTER_MODE custom_mode integer.
 *
 * Mirrors Python `tx.py:_potensic_to_custom_mode()`.
 * Priority order (first match wins):
 * 1. emergency -> BRAKE (17)
 * 2. landing -> LAND (9)
 * 3. rtl -> RTL (6)
 * 4. taking_off -> GUIDED (4)
 * 5. waypoint_mode -> AUTO (3)
 * 6. follow_mode / orbit_mode -> GUIDED (4)
 * 7. disarmed -> STABILIZE (0)
 * 8. attitude mode -> STABILIZE/ALT_HOLD/LOITER
 * 9. fallback -> STABILIZE (0)
 */
internal fun toCustomMode(
    phase: Phase,
    followMode: Boolean,
    orbitMode: Boolean,
    unlocked: Boolean,
    attitudeMode: String,
    missionActive: Boolean,
    waypointMode: Boolean,
): UInt {
    return when {
        phase == Phase.EMERGENCY -> 17u        // BRAKE
        phase == Phase.LANDING -> 9u           // LAND
        phase == Phase.RTL -> 6u               // RTL
        phase == Phase.TAKING_OFF -> 4u        // GUIDED
        missionActive -> 3u                     // AUTO
        unlocked && waypointMode -> 3u          // AUTO (telemetry-confirmed waypoint mode)
        followMode -> 4u                       // GUIDED
        orbitMode -> 7u                        // CIRCLE
        !unlocked -> 0u                        // STABILIZE
        attitudeMode == "attitude" -> 0u       // STABILIZE
        attitudeMode == "optical" -> 2u        // ALT_HOLD
        attitudeMode == "gps" -> 5u            // LOITER
        else -> 0u                             // STABILIZE (fallback)
    }
}

/**
 * Map derived state to MAV_STATE integer for HEARTBEAT.
 *
 * MAV_STATE values:
 *   1 = UNINIT
 *   2 = BOOT
 *   3 = CALIBRATING
 *   4 = STANDBY
 *   5 = ACTIVE
 *   6 = CRITICAL
 *   7 = EMERGENCY
 *
 * Mirrors Python `vehicle_state.py:_to_mav_state()`.
 */
internal fun toMavState(
    phase: Phase,
    emergencyStop: Boolean,
    imuPreparing: Boolean,
    unlocked: Boolean,
    telemetryPresent: Boolean,
): UByte {
    if (!telemetryPresent) return 4u // STANDBY

    return when {
        emergencyStop -> 6u       // CRITICAL
        imuPreparing -> 3u        // CALIBRATING
        unlocked -> 5u            // ACTIVE
        else -> 4u                // STANDBY
    }
}
