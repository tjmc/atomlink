package com.atomlink.aoabridge.mavlink

import android.util.Log
import com.atomlink.aoabridge.mission.MissionItemIntLite
import com.atomlink.aoabridge.mission.MissionMavlinkResponder
import com.atomlink.aoabridge.telemetry.FlightStateLite
import com.atomlink.aoabridge.telemetry.GpsTelemetryLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.api.MavEnumValue
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.connection.MavConnection
import com.divpundir.mavlink.connection.udp.UdpServerMavConnection
import com.divpundir.mavlink.definitions.ardupilotmega.ArdupilotmegaDialect
import com.divpundir.mavlink.definitions.common.CommandAck
import com.divpundir.mavlink.definitions.common.GpsFixType
import com.divpundir.mavlink.definitions.common.GpsRawInt
import com.divpundir.mavlink.definitions.common.MavCmd
import com.divpundir.mavlink.definitions.common.MavFrame as MissionFrameEnum
import com.divpundir.mavlink.definitions.common.MavMissionResult
import com.divpundir.mavlink.definitions.common.MavMissionType
import com.divpundir.mavlink.definitions.common.MavOdidArmStatus
import com.divpundir.mavlink.definitions.common.MavResult
import com.divpundir.mavlink.definitions.common.MavSysStatusSensor
import com.divpundir.mavlink.definitions.common.MissionAck
import com.divpundir.mavlink.definitions.common.MissionCount
import com.divpundir.mavlink.definitions.common.MissionCurrent
import com.divpundir.mavlink.definitions.common.MissionItemInt
import com.divpundir.mavlink.definitions.common.MissionItemReached
import com.divpundir.mavlink.definitions.common.MissionRequest
import com.divpundir.mavlink.definitions.common.MissionRequestInt
import com.divpundir.mavlink.definitions.common.MissionState
import com.divpundir.mavlink.definitions.common.OpenDroneIdArmStatus
import com.divpundir.mavlink.definitions.common.SysStatus
import com.divpundir.mavlink.definitions.minimal.Heartbeat
import com.divpundir.mavlink.definitions.minimal.MavAutopilot
import com.divpundir.mavlink.definitions.minimal.MavModeFlag
import com.divpundir.mavlink.definitions.minimal.MavState
import com.divpundir.mavlink.definitions.minimal.MavType
import com.divpundir.mavlink.definitions.standard.GlobalPositionInt
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class MavlinkUdpServer(
    private val onStatus: (String) -> Unit = {},
    private val onFrame: ((MavFrame<out MavMessage<*>>, MissionMavlinkResponder) -> Unit)? = null,
    private val logger: MavlinkJsonlLogger? = null,
) {
    companion object {
        private const val TAG = "MavlinkUdp"
        const val UDP_PORT = 14550
        private val SYSTEM_ID: UByte = 1u
        private val COMPONENT_ID: UByte = 1u
        private val ODID_COMPONENT_ID: UByte = 236u
        private const val HEARTBEAT_MS = 1000L
        private const val CLIENT_TIMEOUT_MS = 10000L
    }

    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var latestSnapshot: TelemetrySnapshotLite? = null
    @Volatile private var lastClientRxAtMs = 0L
    @Volatile private var customModeOverride: UInt? = null
    @Volatile private var customModeOverrideExpiryMs = 0L
    @Volatile private var armedOverride: Boolean? = null
    @Volatile private var armedOverrideExpiryMs = 0L
    @Volatile private var activeMissionInProgress = false
    private var receiverThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var openingConnection: MavConnection? = null
    private var activeConnection: MavConnection? = null
    private val missionProgressTracker = MissionProgressTracker()

    fun start() {
        synchronized(lock) {
            stopLocked()
            running = true
            publishStatus("MAVLink UDP: listening on :$UDP_PORT, waiting for QGC")
            receiverThread = Thread({ receiverLoop() }, "MavlinkUdpReceiver").apply { start() }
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
            val missionEvent = missionProgressTracker.onSnapshot(snapshot)
            updateActiveMissionStateLocked(missionEvent)

            val connection = activeConnection ?: return
            try {
                sendBasicTelemetryLocked(connection, snapshot)
                missionEvent?.let { sendMissionProgressEventLocked(connection, it) }
            } catch (e: Exception) {
                Log.w(TAG, "Failed sending MAVLink telemetry", e)
                closeActiveConnectionLocked()
            }
        }
    }

    private fun stopLocked() {
        running = false
        receiverThread?.interrupt()
        heartbeatThread?.interrupt()
        receiverThread = null
        heartbeatThread = null
        latestSnapshot = null
        lastClientRxAtMs = 0L
        customModeOverride = null
        customModeOverrideExpiryMs = 0L
        armedOverride = null
        armedOverrideExpiryMs = 0L
        missionProgressTracker.reset()
        activeMissionInProgress = false
        closeActiveConnectionLocked()
        openingConnection?.let {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        openingConnection = null
    }

    private fun receiverLoop() {
        while (running) {
            val connection = UdpServerMavConnection(UDP_PORT, ArdupilotmegaDialect)
            synchronized(lock) {
                if (!running) {
                    try {
                        connection.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                openingConnection = connection
            }
            try {
                publishStatus("MAVLink UDP: listening on :$UDP_PORT, waiting for QGC")
                connection.connect()
                val peer = describePeer(connection)
                synchronized(lock) {
                    openingConnection = null
                    if (!running) {
                        try {
                            connection.close()
                        } catch (_: Exception) {
                        }
                        return
                    }
                    activeConnection = connection
                    lastClientRxAtMs = System.currentTimeMillis()
                }
                publishStatus(
                    if (peer != null) {
                        "MAVLink UDP: connected to $peer"
                    } else {
                        "MAVLink UDP: client connected on :$UDP_PORT"
                    }
                )
                synchronized(lock) {
                    if (activeConnection === connection) {
                        sendHeartbeatLocked(connection, latestSnapshot)
                        latestSnapshot?.let { snapshot ->
                            sendBasicTelemetryLocked(connection, snapshot)
                            snapshot.waypointProgress?.let { progress ->
                                sendMissionProgressEventLocked(
                                    connection,
                                    MissionProgressTracker.Event(
                                        progress = progress,
                                        missionState = MissionState.ACTIVE,
                                        itemReachedSeq = null,
                                    ),
                                )
                            }
                        }
                    }
                }
                while (running) {
                    val frame = connection.next()
                    synchronized(lock) {
                        if (activeConnection === connection) {
                            lastClientRxAtMs = System.currentTimeMillis()
                            logger?.logInbound(frame)
                            onFrame?.let { callback ->
                                try {
                                    callback(frame, buildMissionResponderLocked(connection))
                                } catch (e: Exception) {
                                    Log.w(TAG, "Inbound MAVLink handler failed", e)
                                }
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                if (running) {
                    Log.w(TAG, "UDP MAVLink listener error", e)
                }
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "UDP MAVLink listener failed", e)
                }
            } finally {
                synchronized(lock) {
                    if (openingConnection === connection) {
                        openingConnection = null
                    }
                    if (activeConnection === connection) {
                        closeActiveConnectionLocked()
                    } else {
                        try {
                            connection.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                if (running) {
                    publishStatus("MAVLink UDP: listening on :$UDP_PORT, waiting for QGC")
                }
            }
        }
    }

    private fun heartbeatLoop() {
        while (running) {
            try {
                Thread.sleep(HEARTBEAT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }

            var statusToPublish: String? = null
            synchronized(lock) {
                val tickEvent = missionProgressTracker.onTick(latestSnapshot)
                updateActiveMissionStateLocked(tickEvent)

                val connection = activeConnection
                if (connection != null) {
                    val now = System.currentTimeMillis()
                    if (lastClientRxAtMs > 0L && now - lastClientRxAtMs > CLIENT_TIMEOUT_MS) {
                        Log.i(TAG, "UDP MAVLink client timed out")
                        closeActiveConnectionLocked()
                        statusToPublish = "MAVLink UDP: client timed out, waiting for QGC"
                    } else {
                        try {
                            sendHeartbeatLocked(connection, latestSnapshot)
                            tickEvent?.let { sendMissionProgressEventLocked(connection, it) }
                        } catch (e: Exception) {
                            Log.w(TAG, "UDP MAVLink heartbeat failed", e)
                            closeActiveConnectionLocked()
                            statusToPublish = "MAVLink UDP: client disconnected, waiting for QGC"
                        }
                    }
                }
            }
            statusToPublish?.let { publishStatus(it) }
        }
    }

    private fun closeActiveConnectionLocked() {
        val connection = activeConnection
        activeConnection = null
        lastClientRxAtMs = 0L
        connection?.let {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun publishStatus(text: String) {
        Log.i(TAG, text)
        onStatus(text)
    }

    private fun describePeer(connection: MavConnection): String? {
        return try {
            val field = connection.javaClass.getDeclaredField("channel")
            field.isAccessible = true
            val channel = field.get(connection) as? DatagramChannel ?: return null
            val remote = channel.remoteAddress as? InetSocketAddress ?: return null
            "${remote.address?.hostAddress ?: remote.hostString}:${remote.port}"
        } catch (_: Exception) {
            null
        }
    }

    fun setCustomModeOverride(customMode: UInt?, durationMs: Long) {
        synchronized(lock) {
            customModeOverride = customMode
            customModeOverrideExpiryMs = if (customMode != null && durationMs > 0L) {
                System.currentTimeMillis() + durationMs
            } else {
                0L
            }
        }
    }

    fun setArmedOverride(armed: Boolean?, durationMs: Long) {
        synchronized(lock) {
            armedOverride = armed
            armedOverrideExpiryMs = if (armed != null && durationMs > 0L) {
                System.currentTimeMillis() + durationMs
            } else {
                0L
            }
        }
    }

    private fun sendHeartbeatLocked(connection: MavConnection, snapshot: TelemetrySnapshotLite?) {
        val flightState = snapshot?.flightState
        val baseModeFlags = mutableListOf(
            MavModeFlag.GUIDED_ENABLED,
            MavModeFlag.MANUAL_INPUT_ENABLED,
            MavModeFlag.CUSTOM_MODE_ENABLED,
        )
        val armed = effectiveArmedLocked(flightState)
        if (armed) {
            baseModeFlags += MavModeFlag.SAFETY_ARMED
            baseModeFlags += MavModeFlag.STABILIZE_ENABLED
        }

        val systemStatus = when {
            flightState == null && armed -> MavState.ACTIVE
            flightState == null -> MavState.STANDBY
            flightState.flying -> MavState.ACTIVE
            armed -> MavState.ACTIVE
            else -> MavState.STANDBY
        }

        val heartbeat = Heartbeat {
            type = MavType.QUADROTOR.wrap()
            autopilot = MavAutopilot.ARDUPILOTMEGA.wrap()
            baseMode = baseModeFlags.wrap()
            customMode = effectiveCustomModeLocked(flightState)
            this.systemStatus = systemStatus.wrap()
            mavlinkVersion = 3u
        }
        sendUnsignedV2Locked(connection, heartbeat)
        sendOpenDroneIdStatusLocked(connection, flightState != null)
    }

    private fun effectiveArmedLocked(flightState: FlightStateLite?): Boolean {
        val now = System.currentTimeMillis()
        val override = armedOverride
        if (override != null) {
            if (armedOverrideExpiryMs == 0L || now <= armedOverrideExpiryMs) {
                return override
            }
            armedOverride = null
            armedOverrideExpiryMs = 0L
        }
        return flightState?.unlocked == true
    }

    private fun effectiveCustomModeLocked(flightState: FlightStateLite?): UInt {
        val now = System.currentTimeMillis()
        val override = customModeOverride
        if (override != null) {
            if (customModeOverrideExpiryMs == 0L || now <= customModeOverrideExpiryMs) {
                return override
            }
            customModeOverride = null
            customModeOverrideExpiryMs = 0L
        }
        return if (activeMissionInProgress || flightState?.waypointMode == true) 3u else 0u
    }

    private fun sendOpenDroneIdStatusLocked(connection: MavConnection, hasTelemetry: Boolean) {
        sendUnsignedV2Locked(
            connection,
            systemId = SYSTEM_ID,
            componentId = ODID_COMPONENT_ID,
            message = Heartbeat {
                type = MavType.ODID.wrap()
                autopilot = MavAutopilot.INVALID.wrap()
                baseMode = emptyList<MavModeFlag>().wrap()
                customMode = 0u
                systemStatus = MavState.ACTIVE.wrap()
                mavlinkVersion = 3u
            },
        )
        sendUnsignedV2Locked(
            connection,
            systemId = SYSTEM_ID,
            componentId = ODID_COMPONENT_ID,
            message = OpenDroneIdArmStatus {
                status = if (hasTelemetry) {
                    MavOdidArmStatus.GOOD_TO_ARM.wrap()
                } else {
                    MavOdidArmStatus.PRE_ARM_FAIL_GENERIC.wrap()
                }
                error = if (hasTelemetry) "" else "No telemetry"
            },
        )
    }

    private fun sendBasicTelemetryLocked(connection: MavConnection, snapshot: TelemetrySnapshotLite) {
        val gps = snapshot.gps
        val flightState = snapshot.flightState
        sendUnsignedV2Locked(connection, buildSysStatus(gps, flightState))
        sendUnsignedV2Locked(connection, buildGpsRawInt(gps, flightState))
        sendUnsignedV2Locked(connection, buildGlobalPositionInt(gps))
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

    private fun updateActiveMissionStateLocked(event: MissionProgressTracker.Event?) {
        when (event?.missionState) {
            MissionState.ACTIVE -> activeMissionInProgress = true
            MissionState.COMPLETE -> activeMissionInProgress = false
            null -> Unit
            else -> Unit
        }
    }

    private fun sendMissionProgressEventLocked(connection: MavConnection, event: MissionProgressTracker.Event) {
        val progress = event.progress
        sendUnsignedV2Locked(connection, MissionCurrent {
            seq = progress.wpIndex.coerceIn(0, 65535).toUShort()
            total = progress.wpSum.coerceIn(0, 65535).toUShort()
            missionState = event.missionState.wrap()
            missionMode = 0.toUByte()
            missionId = progress.routeId.toUInt()
            fenceId = 0u
            rallyPointsId = 0u
        })
        event.itemReachedSeq?.let { reachedSeq ->
            sendUnsignedV2Locked(connection, MissionItemReached {
                seq = reachedSeq.coerceIn(0, 65535).toUShort()
            })
        }
    }

    private fun buildMissionResponderLocked(connection: MavConnection): MissionMavlinkResponder =
        object : MissionMavlinkResponder {
            override fun requestMissionItem(
                targetSystem: UByte,
                targetComponent: UByte,
                seq: Int,
                missionType: MavMissionType,
            ) {
                synchronized(lock) {
                    if (activeConnection !== connection) return
                    sendUnsignedV2Locked(connection, MissionRequestInt {
                        this.targetSystem = targetSystem
                        this.targetComponent = targetComponent
                        this.seq = seq.toUShort()
                        this.missionType = missionType.wrap()
                    })
                    sendUnsignedV2Locked(connection, MissionRequest {
                        this.targetSystem = targetSystem
                        this.targetComponent = targetComponent
                        this.seq = seq.toUShort()
                        this.missionType = missionType.wrap()
                    })
                }
            }

            override fun sendMissionAck(
                targetSystem: UByte,
                targetComponent: UByte,
                result: MavMissionResult,
                missionType: MavMissionType,
            ) {
                synchronized(lock) {
                    if (activeConnection !== connection) return
                    sendUnsignedV2Locked(connection, MissionAck {
                        this.targetSystem = targetSystem
                        this.targetComponent = targetComponent
                        type = result.wrap()
                        this.missionType = missionType.wrap()
                        opaqueId = 0u
                    })
                }
            }

            override fun sendMissionCount(
                targetSystem: UByte,
                targetComponent: UByte,
                count: Int,
                opaqueId: Int,
                missionType: MavMissionType,
            ) {
                synchronized(lock) {
                    if (activeConnection !== connection) return
                    sendUnsignedV2Locked(connection, MissionCount {
                        this.targetSystem = targetSystem
                        this.targetComponent = targetComponent
                        this.count = count.toUShort()
                        this.missionType = missionType.wrap()
                        this.opaqueId = opaqueId.toUInt()
                    })
                }
            }

            override fun sendMissionItemInt(
                targetSystem: UByte,
                targetComponent: UByte,
                item: MissionItemIntLite,
                missionType: MavMissionType,
            ) {
                synchronized(lock) {
                    if (activeConnection !== connection) return
                    sendUnsignedV2Locked(connection, MissionItemInt {
                        this.targetSystem = targetSystem
                        this.targetComponent = targetComponent
                        seq = item.seq.toUShort()
                        frame = frameEnumValue(item.frame)
                        command = cmdEnumValue(item.command)
                        current = item.current.toUByte()
                        autocontinue = item.autocontinue.toUByte()
                        param1 = item.param1.toFloat()
                        param2 = item.param2.toFloat()
                        param3 = item.param3.toFloat()
                        param4 = item.param4.toFloat()
                        x = item.x
                        y = item.y
                        z = item.z.toFloat()
                        this.missionType = missionType.wrap()
                    })
                }
            }

            override fun sendCommandAck(targetSystem: UByte, targetComponent: UByte, command: MavCmd, result: MavResult) {
                synchronized(lock) {
                    if (activeConnection !== connection) return
                    sendUnsignedV2Locked(connection, CommandAck {
                        this.command = command.wrap()
                        this.result = result.wrap()
                        progress = 0.toUByte()
                        resultParam2 = 0
                        this.targetSystem = targetSystem
                        this.targetComponent = targetComponent
                    })
                }
            }
        }

    private fun frameEnumValue(value: Int): MavEnumValue<MissionFrameEnum> =
        MissionFrameEnum.entries.firstOrNull { it.value == value.toUInt() }?.wrap()
            ?: MavEnumValue.Companion.fromValue(value.toUInt())

    private fun cmdEnumValue(value: Int): MavEnumValue<MavCmd> =
        MavCmd.entries.firstOrNull { it.value == value.toUInt() }?.wrap()
            ?: MavEnumValue.Companion.fromValue(value.toUInt())

    private fun <T : MavMessage<T>> sendUnsignedV2Locked(connection: MavConnection, message: T) {
        sendUnsignedV2Locked(connection, SYSTEM_ID, COMPONENT_ID, message)
    }

    private fun <T : MavMessage<T>> sendUnsignedV2Locked(
        connection: MavConnection,
        systemId: UByte,
        componentId: UByte,
        message: T,
    ) {
        connection.sendUnsignedV2(systemId, componentId, message)
        logger?.logOutbound(systemId, componentId, message)
    }
}
