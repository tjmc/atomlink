package com.atomlink.aoabridge.mavlink

import android.util.Log
import com.atomlink.aoabridge.telemetry.FlightStateLite
import com.atomlink.aoabridge.telemetry.GpsTelemetryLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.connection.MavConnection
import com.divpundir.mavlink.connection.udp.UdpClientMavConnection
import com.divpundir.mavlink.definitions.ardupilotmega.ArdupilotmegaDialect
import com.divpundir.mavlink.definitions.common.GpsFixType
import com.divpundir.mavlink.definitions.common.GpsRawInt
import com.divpundir.mavlink.definitions.common.MavSysStatusSensor
import com.divpundir.mavlink.definitions.common.SysStatus
import com.divpundir.mavlink.definitions.minimal.Heartbeat
import com.divpundir.mavlink.definitions.minimal.MavAutopilot
import com.divpundir.mavlink.definitions.minimal.MavModeFlag
import com.divpundir.mavlink.definitions.minimal.MavState
import com.divpundir.mavlink.definitions.minimal.MavType
import com.divpundir.mavlink.definitions.standard.GlobalPositionInt
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class MavlinkUdpBroadcaster {
    companion object {
        private const val TAG = "MavlinkUdp"
        private const val UDP_PORT = 14550
        private val SYSTEM_ID: UByte = 1u
        private val COMPONENT_ID: UByte = 1u
        private const val HEARTBEAT_MS = 1000L
    }

    private val lock = Any()
    private val connections = mutableListOf<MavConnection>()
    @Volatile private var running = false
    @Volatile private var latestSnapshot: TelemetrySnapshotLite? = null
    private var heartbeatThread: Thread? = null

    fun start() {
        synchronized(lock) {
            stopLocked()
            val hosts = discoverTargetHosts()
            for (host in hosts) {
                try {
                    val connection = UdpClientMavConnection(host, UDP_PORT, ArdupilotmegaDialect)
                    connection.connect()
                    connections += connection
                    Log.i(TAG, "Connected UDP MAVLink target $host:$UDP_PORT")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed UDP MAVLink target $host:$UDP_PORT", e)
                }
            }
            if (connections.isEmpty()) {
                Log.w(TAG, "No UDP MAVLink targets available")
                return
            }
            running = true
            heartbeatThread = Thread({ heartbeatLoop() }, "MavlinkUdpHeartbeat").apply { start() }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    fun onSnapshot(snapshot: TelemetrySnapshotLite) {
        latestSnapshot = snapshot
        synchronized(lock) {
            if (!running) {
                return
            }
            try {
                sendBasicTelemetryLocked(snapshot)
            } catch (e: Exception) {
                Log.w(TAG, "Failed sending basic MAVLink telemetry", e)
            }
        }
    }

    private fun stopLocked() {
        running = false
        heartbeatThread?.interrupt()
        heartbeatThread = null
        for (connection in connections) {
            try {
                connection.close()
            } catch (_: Exception) {
            }
        }
        connections.clear()
    }

    private fun heartbeatLoop() {
        while (running) {
            try {
                val snapshot = latestSnapshot
                synchronized(lock) {
                    if (running) {
                        sendHeartbeatLocked(snapshot)
                    }
                }
                Thread.sleep(HEARTBEAT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (e: Exception) {
                Log.w(TAG, "Heartbeat loop error", e)
            }
        }
    }

    private fun sendHeartbeatLocked(snapshot: TelemetrySnapshotLite?) {
        val flightState = snapshot?.flightState
        val baseModeFlags = mutableListOf(
            MavModeFlag.GUIDED_ENABLED,
            MavModeFlag.MANUAL_INPUT_ENABLED,
            MavModeFlag.CUSTOM_MODE_ENABLED,
        )
        if (flightState?.unlocked == true) {
            baseModeFlags += MavModeFlag.SAFETY_ARMED
            baseModeFlags += MavModeFlag.STABILIZE_ENABLED
        }

        val systemStatus = when {
            flightState == null -> MavState.STANDBY
            flightState.flying -> MavState.ACTIVE
            flightState.unlocked -> MavState.ACTIVE
            else -> MavState.STANDBY
        }

        val heartbeat = Heartbeat {
            type = MavType.QUADROTOR.wrap()
            autopilot = MavAutopilot.ARDUPILOTMEGA.wrap()
            baseMode = baseModeFlags.wrap()
            customMode = 0u
            this.systemStatus = systemStatus.wrap()
            mavlinkVersion = 3u
        }
        sendUnsignedV2Locked(heartbeat)
    }

    private fun sendBasicTelemetryLocked(snapshot: TelemetrySnapshotLite) {
        val gps = snapshot.gps
        val flightState = snapshot.flightState
        sendUnsignedV2Locked(buildSysStatus(gps, flightState))
        sendUnsignedV2Locked(buildGpsRawInt(gps, flightState))
        sendUnsignedV2Locked(buildGlobalPositionInt(gps))
    }

    private fun buildSysStatus(gps: GpsTelemetryLite?, flightState: FlightStateLite?): SysStatus {
        val present = mutableListOf(
            MavSysStatusSensor._3D_GYRO,
            MavSysStatusSensor._3D_ACCEL,
            MavSysStatusSensor.ABSOLUTE_PRESSURE,
            MavSysStatusSensor.GPS,
            MavSysStatusSensor.ANGULAR_RATE_CONTROL,
            MavSysStatusSensor.ATTITUDE_STABILIZATION,
            MavSysStatusSensor.Z_ALTITUDE_CONTROL,
            MavSysStatusSensor.XY_POSITION_CONTROL,
            MavSysStatusSensor.MOTOR_OUTPUTS,
            MavSysStatusSensor.RC_RECEIVER,
            MavSysStatusSensor.BATTERY,
            MavSysStatusSensor.MAV_SYS_STATUS_PREARM_CHECK,
        )
        val health = present.toMutableList()
        if (flightState == null) {
            health.remove(MavSysStatusSensor.MAV_SYS_STATUS_PREARM_CHECK)
        }
        if (flightState?.gpsDataReceived != true) {
            health.remove(MavSysStatusSensor.GPS)
        }
        val voltageMv = ((gps?.voltage ?: 0.0) * 1000.0).roundToInt().coerceIn(0, 65535)
        val remaining = gps?.batteryPct?.coerceIn(0, 100) ?: -1
        return SysStatus {
            onboardControlSensorsPresent = present.wrap()
            onboardControlSensorsEnabled = present.wrap()
            onboardControlSensorsHealth = health.wrap()
            voltageBattery = voltageMv.toUShort()
            currentBattery = (-1).toShort()
            batteryRemaining = if (remaining >= 0) remaining.toByte() else (-1).toByte()
        }
    }

    private fun buildGpsRawInt(gps: GpsTelemetryLite?, flightState: FlightStateLite?): GpsRawInt {
        val fixType = when {
            gps == null -> GpsFixType.NO_GPS
            flightState?.gpsDataReceived != true || gps.satelliteCount <= 0 -> GpsFixType.NO_FIX
            gps.satelliteCount >= 5 -> GpsFixType._3D_FIX
            else -> GpsFixType._2D_FIX
        }
        val lat = if (gps != null && gps.satelliteCount > 0) (gps.latitudeDeg * 1e7).roundToInt() else 0
        val lon = if (gps != null && gps.satelliteCount > 0) (gps.longitudeDeg * 1e7).roundToInt() else 0
        val alt = if (gps != null && gps.satelliteCount > 0) (gps.altitudeM * 1000.0).roundToInt() else 0
        val vel = ((gps?.horizSpeedMs ?: 0.0) * 100.0).roundToInt().coerceIn(0, 65535)
        val cog = ((gps?.headingDeg ?: 0.0) * 100.0).roundToInt().coerceIn(0, 35999)
        val yaw = cog.coerceIn(0, 36000)
        return GpsRawInt {
            timeUsec = (System.currentTimeMillis() * 1000L).toULong()
            this.fixType = fixType.wrap()
            this.lat = lat
            this.lon = lon
            this.alt = alt
            eph = 999u
            epv = 999u
            this.vel = vel.toUShort()
            this.cog = cog.toUShort()
            satellitesVisible = (gps?.satelliteCount ?: 0).coerceIn(0, 255).toUByte()
            this.yaw = yaw.toUShort()
        }
    }

    private fun buildGlobalPositionInt(gps: GpsTelemetryLite?): GlobalPositionInt {
        val lat = if (gps != null && gps.satelliteCount > 0) (gps.latitudeDeg * 1e7).roundToInt() else 0
        val lon = if (gps != null && gps.satelliteCount > 0) (gps.longitudeDeg * 1e7).roundToInt() else 0
        val alt = if (gps != null && gps.satelliteCount > 0) (gps.altitudeM * 1000.0).roundToInt() else 0
        val relativeAlt = if (gps != null && gps.satelliteCount > 0) {
            (gps.heightFromHomeM * 1000.0).roundToInt()
        } else {
            alt
        }
        val headingRad = Math.toRadians(gps?.headingDeg ?: 0.0)
        val vx = ((gps?.horizSpeedMs ?: 0.0) * cos(headingRad) * 100.0).roundToInt().coerceIn(-32768, 32767)
        val vy = ((gps?.horizSpeedMs ?: 0.0) * sin(headingRad) * 100.0).roundToInt().coerceIn(-32768, 32767)
        val vz = ((gps?.vertSpeedMs ?: 0.0) * 100.0).roundToInt().coerceIn(-32768, 32767)
        val hdg = ((gps?.headingDeg ?: 0.0) * 100.0).roundToInt().coerceIn(0, 35999)
        return GlobalPositionInt {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            this.lat = lat
            this.lon = lon
            this.alt = alt
            this.relativeAlt = relativeAlt
            this.vx = vx.toShort()
            this.vy = vy.toShort()
            this.vz = vz.toShort()
            this.hdg = hdg.toUShort()
        }
    }

    private fun <T : com.divpundir.mavlink.api.MavMessage<T>> sendUnsignedV2Locked(message: T) {
        val failures = mutableListOf<MavConnection>()
        for (connection in connections) {
            try {
                connection.sendUnsignedV2(SYSTEM_ID, COMPONENT_ID, message)
            } catch (e: IOException) {
                Log.w(TAG, "UDP MAVLink send failed", e)
                failures += connection
            }
        }
        if (failures.isNotEmpty()) {
            failures.forEach {
                try {
                    it.close()
                } catch (_: Exception) {
                }
                connections.remove(it)
            }
            if (connections.isEmpty()) {
                running = false
            }
        }
    }

    private fun discoverTargetHosts(): List<String> {
        val hosts = linkedSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return listOf("255.255.255.255")
            while (interfaces.hasMoreElements()) {
                val network = interfaces.nextElement()
                if (!network.isUp || network.isLoopback) {
                    continue
                }
                for (address in network.interfaceAddresses) {
                    val broadcast = address.broadcast
                    if (broadcast is Inet4Address) {
                        hosts += broadcast.hostAddress ?: continue
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to discover broadcast hosts", e)
        }
        if (hosts.isEmpty()) {
            hosts += "255.255.255.255"
        }
        return hosts.toList()
    }
}
