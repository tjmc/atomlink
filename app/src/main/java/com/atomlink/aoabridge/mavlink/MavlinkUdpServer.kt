package com.atomlink.aoabridge.mavlink

import android.os.SystemClock
import android.util.Log
import com.atomlink.aoabridge.mission.MissionItemIntLite
import com.atomlink.aoabridge.mission.MissionMavlinkResponder
import com.atomlink.aoabridge.mission.WaypointProtocol
import com.atomlink.aoabridge.telemetry.BatteryDataLite
import com.atomlink.aoabridge.telemetry.CameraModeStatusLite
import com.atomlink.aoabridge.telemetry.CameraThermalLite
import com.atomlink.aoabridge.telemetry.FlightStateLite
import com.atomlink.aoabridge.telemetry.GeoTelemetryLite
import com.atomlink.aoabridge.telemetry.GimbalStateLite
import com.atomlink.aoabridge.telemetry.GpsTelemetryLite
import com.atomlink.aoabridge.telemetry.FlightRevLogLite
import com.atomlink.aoabridge.telemetry.RCStickValuesLite
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.api.MavEnumValue
import com.divpundir.mavlink.api.wrap
import com.divpundir.mavlink.connection.MavConnection
import com.divpundir.mavlink.connection.udp.UdpServerMavConnection
import com.divpundir.mavlink.definitions.ardupilotmega.ArdupilotmegaDialect
import com.divpundir.mavlink.definitions.common.Attitude
import com.divpundir.mavlink.definitions.common.BatteryStatus
import com.divpundir.mavlink.definitions.common.CameraCapFlags
import com.divpundir.mavlink.definitions.common.CameraCaptureStatus
import com.divpundir.mavlink.definitions.common.CameraInformation
import com.divpundir.mavlink.definitions.common.CameraMode
import com.divpundir.mavlink.definitions.common.CameraSettings
import com.divpundir.mavlink.definitions.common.CommandAck
import com.divpundir.mavlink.definitions.common.GimbalDeviceAttitudeStatus
import com.divpundir.mavlink.definitions.common.GimbalDeviceCapFlags
import com.divpundir.mavlink.definitions.common.GimbalDeviceErrorFlags
import com.divpundir.mavlink.definitions.common.GimbalDeviceFlags
import com.divpundir.mavlink.definitions.common.GimbalDeviceInformation
import com.divpundir.mavlink.definitions.common.GimbalManagerCapFlags
import com.divpundir.mavlink.definitions.common.GimbalManagerFlags
import com.divpundir.mavlink.definitions.common.GimbalManagerInformation
import com.divpundir.mavlink.definitions.common.GimbalManagerStatus
import com.divpundir.mavlink.definitions.common.Statustext
import com.divpundir.mavlink.definitions.common.StorageInformation
import com.divpundir.mavlink.definitions.common.StorageStatus
import com.divpundir.mavlink.definitions.common.StorageType
import com.divpundir.mavlink.definitions.common.VideoStreamEncoding
import com.divpundir.mavlink.definitions.common.VideoStreamInformation
import com.divpundir.mavlink.definitions.common.VideoStreamStatus
import com.divpundir.mavlink.definitions.common.VideoStreamStatusFlags
import com.divpundir.mavlink.definitions.common.VideoStreamType
import com.divpundir.mavlink.definitions.common.DistanceSensor
import com.divpundir.mavlink.definitions.common.OnboardComputerStatus
import com.divpundir.mavlink.definitions.common.MavBatteryFunction
import com.divpundir.mavlink.definitions.common.MavBatteryType
import com.divpundir.mavlink.definitions.common.MavDistanceSensor
import com.divpundir.mavlink.definitions.common.NavControllerOutput
import com.divpundir.mavlink.definitions.common.MavSensorOrientation
import com.divpundir.mavlink.definitions.common.MavSeverity
import com.divpundir.mavlink.definitions.ardupilotmega.EscTelemetry1To4
import com.divpundir.mavlink.definitions.common.RcChannels
import com.divpundir.mavlink.definitions.common.ScaledImu
import com.divpundir.mavlink.definitions.common.CommandInt
import com.divpundir.mavlink.definitions.common.CommandLong
import com.divpundir.mavlink.definitions.common.FileTransferProtocol
import com.divpundir.mavlink.definitions.common.ExtendedSysState
import com.divpundir.mavlink.definitions.common.GpsFixType
import com.divpundir.mavlink.definitions.common.GpsRawInt
import com.divpundir.mavlink.definitions.common.HomePosition
import com.divpundir.mavlink.definitions.common.MavLandedState
import com.divpundir.mavlink.definitions.common.MavVtolState
import com.divpundir.mavlink.definitions.common.SystemTime
import com.divpundir.mavlink.definitions.common.VfrHud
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
import com.divpundir.mavlink.definitions.common.MissionRequestInt
import com.divpundir.mavlink.definitions.common.MissionSetCurrent
import com.divpundir.mavlink.definitions.common.MissionState
import com.divpundir.mavlink.definitions.common.OpenDroneIdArmStatus
import com.divpundir.mavlink.definitions.common.ParamExtAck
import com.divpundir.mavlink.definitions.common.ParamExtRequestList
import com.divpundir.mavlink.definitions.common.ParamExtRequestRead
import com.divpundir.mavlink.definitions.common.ParamExtSet
import com.divpundir.mavlink.definitions.common.ParamExtValue
import com.divpundir.mavlink.definitions.common.MavParamExtType
import com.divpundir.mavlink.definitions.common.ParamAck
import com.divpundir.mavlink.definitions.common.ParamRequestList
import com.divpundir.mavlink.definitions.common.ParamRequestRead
import com.divpundir.mavlink.definitions.common.ParamSet
import com.divpundir.mavlink.definitions.common.ParamValue
import com.divpundir.mavlink.definitions.common.ProtocolVersion
import com.divpundir.mavlink.definitions.common.SysStatus
import com.divpundir.mavlink.definitions.minimal.Heartbeat
import com.divpundir.mavlink.definitions.minimal.MavAutopilot
import com.divpundir.mavlink.definitions.minimal.MavModeFlag
import com.divpundir.mavlink.definitions.minimal.MavState
import com.divpundir.mavlink.definitions.minimal.MavType
import com.divpundir.mavlink.definitions.standard.AutopilotVersion
import com.divpundir.mavlink.definitions.standard.GlobalPositionInt
import com.divpundir.mavlink.definitions.standard.MavProtocolCapability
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
    private val compatibilityParameters: CompatibilityParameterStore = CompatibilityParameterStore(SYSTEM_ID),
    sendPotensicFrame: ((ByteArray, String) -> Boolean)? = null,
    private val videoStreamUriProvider: () -> String? = { null },
    private val onMissionComplete: () -> Unit = {},
) {
    /**
     * `sendPotensicFrame` wrapped to record the `source` tag into the current
     * dispatch trace, if any. See MavlinkDispatchTrace.kt.
     */
    private val sendPotensicFrame: ((ByteArray, String) -> Boolean)? =
        sendPotensicFrame?.let { original ->
            { frame, source ->
                currentDispatchTrace?.potensicFrames?.add(source)
                original(frame, source)
            }
        }

    /**
     * Per-inbound-frame dispatch scratch, guarded by [lock]. Set by the UDP
     * listener before builtin/fallback dispatch and cleared afterwards.
     */
    private var currentDispatchTrace: DispatchTrace? = null
    companion object {
        private const val TAG = "MavlinkUdp"
        const val UDP_PORT = 14550
        private val SYSTEM_ID: UByte = 1u
        private val COMPONENT_ID: UByte = 1u
        private val ODID_COMPONENT_ID: UByte = 236u
        private val GIMBAL_COMPONENT_ID: UByte = 187u
        // Must be MAV_COMP_ID_CAMERA (100). QGC only accepts camera messages
        // (HEARTBEAT/CAMERA_INFORMATION/VIDEO_STREAM_INFORMATION) from component
        // IDs in the range MAV_COMP_ID_CAMERA..MAV_COMP_ID_CAMERA6 (100..105);
        // anything else (e.g. 180) is dropped and the camera/stream never
        // appears. Mirrors the Python bridge (MAV_COMP_ID_CAMERA).
        private val CAMERA_COMPONENT_ID: UByte = 100u
        private const val HEARTBEAT_MS = 1000L
        private const val CLIENT_TIMEOUT_MS = 10000L
        private const val MAVFTP_OPCODE_OPEN_FILE_RO = 4
        private const val MAVFTP_OPCODE_READ = 5
        private const val MAVFTP_OPCODE_BURST_READ = 9
        private const val MAVFTP_OPCODE_TERMINATE_SESSION = 7
        private const val MAVFTP_OPCODE_ACK = 128
        private const val MAVFTP_OPCODE_NAK = 129
        private const val MAVFTP_ERROR_EOF = 6
        private const val MAVFTP_ERROR_UNKNOWN_COMMAND = 7
        private const val MAVFTP_ERROR_FILE_NOT_FOUND = 10
        private const val MAVFTP_FILE_NAME = "camdef.xml"
        private const val BRIDGE_SW_VERSION = 0x01030420u
        private const val CAMERA_MODE_PENDING_GRACE_MS = 30_000L
        private const val CAMERA_RECORD_STATE_PENDING_GRACE_MS = 2000L
        private const val CAMERA_RECORD_ACK_PROGRESS_MS = 1000L
        private const val CAMERA_RECORD_ACK_TIMEOUT_MS = 5000L
        private const val CAMERA_VIDEO_RESTART_COOLDOWN_MS = 1500L
        private const val VIDEO_CAPTURE_STATUS_STOPPED = 0
        private const val VIDEO_CAPTURE_STATUS_RUNNING = 1
        private const val PHOTO_CAPTURE_IDLE = 0
        private const val PHOTO_CAPTURE_IN_PROGRESS = 1
        private const val PHOTO_CAPTURE_INTERVAL_IDLE = 2
        private const val PHOTO_CAPTURE_INTERVAL_IN_PROGRESS = 3
        private val SUPPORTED_PHOTO_RATIO_VALUES = linkedSetOf("16:9", "4:3", "9:16")
        private val PHOTO_RATIO_TO_RESOLUTION_CODE = mapOf(
            "16:9" to 0,
            "4:3" to 1,
            "9:16" to 7,
        )
        private val SUPPORTED_VIDEO_RES_VALUES = linkedSetOf(
            "4K 30fps", "2.7K 30fps", "1080p 60fps", "1080p 30fps",
            "1080p 30fps 9:16", "1440p 30fps 4:3",
        )
        private val VIDEO_RES_TO_CODE = mapOf(
            "4K 30fps" to 0,
            "2.7K 30fps" to 1,
            "1080p 60fps" to 3,
            "1080p 30fps" to 5,
            "1080p 30fps 9:16" to 14,
            "1440p 30fps 4:3" to 15,
        )
        private val SUPPORTED_SHUTTER_VALUES = setOf(
            "1/6400", "1/5000", "1/4000", "1/3200", "1/2500", "1/2000", "1/1600", "1/1250",
            "1/1000", "1/800", "1/640", "1/500", "1/400", "1/320", "1/240", "1/200",
            "1/160", "1/120", "1/100", "1/80", "1/60", "1/50", "1/40", "1/30", "1/24",
            "1/20", "1/15", "1/12.5", "1/10", "1/8", "1/6.25", "1/5", "1/4", "1/3",
            "1/2.5", "1/2", "1/1.67", "1/1.25", "1", "1.3", "1.6", "2", "2.5", "3",
            "3.2", "4", "5", "6", "7", "8",
        )
        private val SUPPORTED_RECORD_SHUTTER_VALUES = linkedSetOf(
            "1/6400", "1/5000", "1/4000", "1/3200", "1/2500", "1/2000", "1/1600", "1/1250",
            "1/1000", "1/800", "1/640", "1/500", "1/400", "1/320", "1/240", "1/200",
            "1/160", "1/120", "1/100", "1/80", "1/60", "1/50", "1/40", "1/30", "1/24",
        )
        private val LEGACY_SHUTTER_US_TO_VALUE = mapOf(
            156 to "1/6400",
            200 to "1/5000",
            250 to "1/4000",
            312 to "1/3200",
            400 to "1/2500",
            500 to "1/2000",
            625 to "1/1600",
            800 to "1/1250",
            1000 to "1/1000",
            1250 to "1/800",
            1562 to "1/640",
            2000 to "1/500",
            2500 to "1/400",
            3125 to "1/320",
            4167 to "1/240",
            5000 to "1/200",
            6250 to "1/160",
            8333 to "1/120",
            10000 to "1/100",
            12500 to "1/80",
            16667 to "1/60",
            20000 to "1/50",
            25000 to "1/40",
            33333 to "1/30",
            41667 to "1/24",
            50000 to "1/20",
            66667 to "1/15",
            80000 to "1/12.5",
            100000 to "1/10",
            125000 to "1/8",
            160000 to "1/6.25",
            200000 to "1/5",
            250000 to "1/4",
            333330 to "1/3",
            400000 to "1/2.5",
            500000 to "1/2",
            600000 to "1/1.67",
            800000 to "1/1.25",
            1000000 to "1",
            1300000 to "1.3",
            1600000 to "1.6",
            2000000 to "2",
            2500000 to "2.5",
            3000000 to "3",
            3200000 to "3.2",
            4000000 to "4",
            5000000 to "5",
            6000000 to "6",
            7000000 to "7",
            8000000 to "8",
        )
    }

    private data class PendingVideoCommand(
        val command: MavCmd,
        val targetSystem: UByte,
        val targetComponent: UByte,
        val desiredRunning: Boolean,
        val deadlineElapsedMs: Long,
        var nextProgressAtMs: Long,
    )

    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var latestSnapshot: TelemetrySnapshotLite? = null
    @Volatile private var lastClientRxAtMs = 0L
    @Volatile private var customModeOverride: UInt? = null
    @Volatile private var customModeOverrideExpiryMs = 0L
    @Volatile private var armedOverride: Boolean? = null
    @Volatile private var armedOverrideExpiryMs = 0L
    @Volatile private var activeMissionInProgress = false
    @Volatile private var lastLowPowerMode: Boolean? = null
    // Camera state (mutable, guarded by lock)
    private var cameraZoomLevel = 0f
    private var cameraMode: CameraMode = CameraMode.IMAGE
    // Camera ISO / shutter speed state (populated by PARAM_EXT_SET, used by buildCameraSettings)
    // Shutter is stored as the exact stock-app string form (e.g. "1/1000",
    // "1/12.5", "1.3").  The Potensic serializer derives ssUp/ssDown from
    // that string, not from microseconds.
    private var cameraIso: Int = 100
    private var cameraShutterSpdValue: String = "1/1000"
    private var cameraPhotoRatioValue: String = "16:9"
    private var cameraVideoResValue: String = "4K 30fps"
    private var cameraImageStatus: Int = PHOTO_CAPTURE_IDLE
    private var cameraVideoStatus: Int = VIDEO_CAPTURE_STATUS_STOPPED
    private var cameraSdCardStateCode: Int = 0
    private var cameraImageCount: Int = 0
    private var cameraRecordingStartElapsedMs: Long? = null
    private var pendingCameraMode: CameraMode? = null
    private var pendingCameraModeExpiresAtMs: Long = 0L
    private var pendingVideoStateRunning: Boolean? = null
    private var pendingVideoStateExpiresAtMs: Long = 0L
    private var pendingVideoCommand: PendingVideoCommand? = null
    private var videoRestartBlockedUntilMs: Long = 0L
    // MAVFTP simple session state: sessionId -> file bytes
    private val mavftpOpenFiles = mutableMapOf<Byte, ByteArray>()
    private var receiverThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var openingConnection: MavConnection? = null
    private var activeConnection: MavConnection? = null
    private val missionProgressTracker = MissionProgressTracker()
    private val stateTransitionTracker = StateTransitionTracker()
    private val telemetryScheduler = TelemetryScheduler()
    private var homePosition: GpsTelemetryLite? = null
    private var homePositionCaptured = false

    fun start() {
        synchronized(lock) {
            stopLocked()
            running = true
            publishStatus("MAVLink UDP: listening on :$UDP_PORT, waiting for QGC")
            registerTelemetryEmitters()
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

            // Capture home position on first GPS fix with enough satellites and valid altitude
            if (!homePositionCaptured && snapshot.gps != null) {
                val gps = snapshot.gps
                if (gps.satelliteCount >= 5 && gps.altitudeM >= 0) {
                    homePosition = gps
                    homePositionCaptured = true
                }
            }

            val connection = activeConnection

            // Camera thermal: detect low-power-mode transitions for STATUSTEXT.
            // Skip the first frame (lastLowPowerMode == null) to avoid a spurious
            // "cleared" message when the camera starts cold.
            snapshot.cameraThermal?.let { thermal ->
                val isLowPower = thermal.isLowPowerMode
                val prev = lastLowPowerMode
                lastLowPowerMode = isLowPower
                if (prev != null && isLowPower != prev && connection != null) {
                    val msg = if (isLowPower) {
                        "Low Power Mode: camera thermal throttling (cam=${thermal.camTempC}C)"
                    } else {
                        "Low Power Mode cleared (cam=${thermal.camTempC}C)"
                    }
                    sendUnsignedV2Locked(connection, Statustext {
                        severity = MavSeverity.NOTICE.wrap()
                        text = msg
                    })
                }
            }
            syncCameraTelemetryLocked(snapshot.cameraModeStatus, connection)
            syncCameraRecordStateLocked(snapshot.cameraRecordState, connection)
            if (connection == null) {
                return
            }
            try {
                missionEvent?.let { sendMissionProgressEventLocked(connection, it) }
                // Rate-limited telemetry emission at the (high) telemetry-snapshot rate,
                // so registered sub-second intervals (e.g. 200ms) are honored.
                telemetryScheduler.tick(System.currentTimeMillis(), connection, snapshot)
            } catch (e: Exception) {
                Log.w(TAG, "Failed sending MAVLink telemetry", e)
                closeActiveConnectionLocked()
            }
        }
    }

    /**
     * Reset the MissionProgressTracker so a paused mission does not emit
     * a spurious completion on timeout.
     */
    fun resetMissionProgress() {
        synchronized(lock) {
            missionProgressTracker.reset()
        }
    }

    /**
     * Broadcast a STATUSTEXT to the currently locked-on GCS peer. Used by
     * background mission workers (e.g. camera-interval hard-gate failures)
     * that outlive the per-frame [MissionMavlinkResponder] instance.
     */
    fun broadcastStatusText(severity: MavSeverity, text: String) {
        synchronized(lock) {
            val connection = activeConnection ?: return
            sendUnsignedV2Locked(connection, Statustext {
                this.severity = severity.wrap()
                this.text = text
            })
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
        stateTransitionTracker.reset()
        telemetryScheduler.reset()
        homePosition = null
        homePositionCaptured = false
        activeMissionInProgress = false
        cameraImageStatus = PHOTO_CAPTURE_IDLE
        cameraVideoStatus = VIDEO_CAPTURE_STATUS_STOPPED
        cameraSdCardStateCode = 0
        cameraImageCount = 0
        cameraRecordingStartElapsedMs = null
        pendingCameraMode = null
        pendingCameraModeExpiresAtMs = 0L
        pendingVideoStateRunning = null
        pendingVideoStateExpiresAtMs = 0L
        pendingVideoCommand = null
        videoRestartBlockedUntilMs = 0L
        mavftpOpenFiles.clear()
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
                            val trace = buildDispatchTraceLocked(frame)
                            currentDispatchTrace = trace
                            try {
                                val consumed = handleBuiltinFrameLocked(connection, frame)
                                trace.consumedByBuiltin = consumed
                                if (!consumed) {
                                    onFrame?.let { callback ->
                                        try {
                                            callback(frame, buildMissionResponderLocked(connection))
                                        } catch (e: Exception) {
                                            Log.w(TAG, "Inbound MAVLink handler failed", e)
                                        }
                                    }
                                }
                            } finally {
                                try {
                                    logger?.logDispatch(trace)
                                } catch (e: Exception) {
                                    Log.w(TAG, "Failed to log MAVLink dispatch trace", e)
                                } finally {
                                    currentDispatchTrace = null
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
                val tickEvent = missionProgressTracker.onTick(SystemClock.elapsedRealtime())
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
                            processPendingVideoCommandLocked(connection)
                            tickEvent?.let { sendMissionProgressEventLocked(connection, it) }
                            // Check for state transitions and emit STATUSTEXT
                            val transitions = stateTransitionTracker.checkTransitions(latestSnapshot?.flightState)
                            for ((severity, text) in transitions) {
                                sendUnsignedV2Locked(connection, stateTransitionTracker.buildStatustext(severity, text))
                            }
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
        val armed = effectiveArmedLocked(flightState)
        val vstate = deriveVehicleState(flightState, activeMissionInProgress)

        val telemetryPresent = (flightState != null)

        // Resolve the active custom-mode override once (applies expiry as a side effect)
        // so both the CUSTOM_MODE_ENABLED flag and the customMode value stay consistent.
        val activeCustomModeOverride = activeCustomModeOverrideLocked()

        val baseModeFlags = mutableListOf(
            MavModeFlag.GUIDED_ENABLED,
            MavModeFlag.MANUAL_INPUT_ENABLED,
        )
        // Only advertise a valid flight mode when telemetry is present or an override is active.
        if (telemetryPresent || activeCustomModeOverride != null) {
            baseModeFlags += MavModeFlag.CUSTOM_MODE_ENABLED
        }
        if (armed) {
            baseModeFlags += MavModeFlag.SAFETY_ARMED
            baseModeFlags += MavModeFlag.STABILIZE_ENABLED
        }

        val customMode = activeCustomModeOverride ?: vstate.customModeInt
        val systemStatusMav = vstate.mavStateInt

        val heartbeat = Heartbeat {
            type = MavType.QUADROTOR.wrap()
            autopilot = MavAutopilot.ARDUPILOTMEGA.wrap()
            baseMode = baseModeFlags.wrap()
            this.customMode = customMode
            this.systemStatus = MavState.entries.firstOrNull { it.value == systemStatusMav.toUInt() }
                ?.wrap() ?: MavState.STANDBY.wrap()
            mavlinkVersion = 3u
        }
        sendUnsignedV2Locked(connection, heartbeat)
        sendOpenDroneIdStatusLocked(connection, telemetryPresent)
        sendGimbalAndCameraHeartbeatsLocked(connection, snapshot?.gimbal)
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

    /**
     * Current armed state (telemetry `unlocked` bit + armed override), or
     * null when no telemetry snapshot is available. Used by
     * MissionProtocolHandler for the mission-resume safety gate.
     */
    fun currentArmedState(): Boolean? {
        val snapshot = latestSnapshot ?: return null
        synchronized(lock) {
            return effectiveArmedLocked(snapshot.flightState)
        }
    }

    /**
     * Return the currently-active custom-mode override, or null if none is set or it
     * has expired. Clears the stored override when it has expired (side effect).
     */
    private fun activeCustomModeOverrideLocked(): UInt? {
        val override = customModeOverride ?: return null
        val now = System.currentTimeMillis()
        if (customModeOverrideExpiryMs == 0L || now <= customModeOverrideExpiryMs) {
            return override
        }
        customModeOverride = null
        customModeOverrideExpiryMs = 0L
        return null
    }

    private fun sendGimbalAndCameraHeartbeatsLocked(connection: MavConnection, gimbal: GimbalStateLite? = null) {
        sendUnsignedV2Locked(
            connection,
            systemId = SYSTEM_ID,
            componentId = GIMBAL_COMPONENT_ID,
            message = Heartbeat {
                type = MavType.GIMBAL.wrap()
                autopilot = MavAutopilot.INVALID.wrap()
                baseMode = emptyList<MavModeFlag>().wrap()
                customMode = 0u
                systemStatus = MavState.ACTIVE.wrap()
                mavlinkVersion = 3u
            },
        )
        // GIMBAL_DEVICE_ATTITUDE_STATUS (285) is what makes QGC actually instantiate
        // the gimbal (and show its controls). Mirrors Python emit_gimbal_device_attitude_status,
        // which is skipped when no gimbal telemetry is present.
        gimbal?.let {
            sendUnsignedV2Locked(
                connection,
                systemId = SYSTEM_ID,
                componentId = GIMBAL_COMPONENT_ID,
                message = buildGimbalDeviceAttitudeStatus(it),
            )
        }
        sendUnsignedV2Locked(
            connection,
            systemId = SYSTEM_ID,
            componentId = CAMERA_COMPONENT_ID,
            message = Heartbeat {
                type = MavType.CAMERA.wrap()
                autopilot = MavAutopilot.INVALID.wrap()
                baseMode = emptyList<MavModeFlag>().wrap()
                customMode = 0u
                systemStatus = MavState.ACTIVE.wrap()
                mavlinkVersion = 3u
            },
        )
        // Python parity: QGC creates the camera object from CAMERA_INFORMATION,
        // and only then associates VIDEO_STREAM_INFORMATION with it. Emit camera
        // information/status proactively with the camera heartbeat so QGC does
        // not have to win the request/response race before seeing stream info.
        sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraInformation())
        sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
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
        val alt = if (gps != null && gps.satelliteCount > 0 && gps.altitudeM >= 0) (gps.altitudeM * 1000.0).roundToInt() else 0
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
        val hasValidAlt = gps != null && gps.satelliteCount > 0 && gps.altitudeM >= 0
        val lat = if (gps != null && gps.satelliteCount > 0) (gps.latitudeDeg * 1e7).roundToInt() else 0
        val lon = if (gps != null && gps.satelliteCount > 0) (gps.longitudeDeg * 1e7).roundToInt() else 0
        val alt = if (hasValidAlt) (gps.altitudeM * 1000.0).roundToInt() else 0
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
            MissionState.COMPLETE -> {
                val wasActive = activeMissionInProgress
                activeMissionInProgress = false
                if (wasActive && event.completionSource != null) {
                    onMissionComplete()
                }
            }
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

    private fun handleBuiltinFrameLocked(connection: MavConnection, frame: MavFrame<out MavMessage<*>>): Boolean =
        when (val message = frame.message) {
            is CommandLong -> handleBuiltinCommandLocked(
                connection, frame,
                message.targetSystem, message.targetComponent,
                message.command.entry,
                message.param1, message.param2, message.param3,
            )
            is CommandInt -> handleBuiltinCommandLocked(
                connection, frame,
                message.targetSystem, message.targetComponent,
                message.command.entry,
                message.param1, message.param2, message.param3,
            )
            is ParamRequestList -> handleParamRequestListLocked(connection, message)
            is ParamRequestRead -> handleParamRequestReadLocked(connection, message)
            is ParamSet -> handleParamSetLocked(connection, message)
            is MissionSetCurrent -> handleMissionSetCurrentLocked(connection, message)
            is ParamExtRequestList -> handleParamExtRequestListLocked(connection, frame, message)
            is ParamExtRequestRead -> handleParamExtRequestReadLocked(connection, frame, message)
            is ParamExtSet -> handleParamExtSetLocked(connection, frame, message)
            is FileTransferProtocol -> handleFileTransferProtocolLocked(connection, frame, message)
            else -> false
        }

    private fun handleMissionSetCurrentLocked(connection: MavConnection, message: MissionSetCurrent): Boolean {
        if (!isForLocalTarget(message.targetSystem, message.targetComponent)) {
            return true
        }
        // MissionPlanner's setWPCurrent() waits for any MISSION_CURRENT after
        // MISSION_SET_CURRENT. Potensic mission start/resume is still handled by
        // COMMAND_LONG/AUTO paths; this immediate echo prevents MissionPlanner UI
        // timeouts for Set WP / Resume flows without claiming Potensic state changed.
        val progress = latestSnapshot?.waypointProgress
        sendUnsignedV2Locked(connection, MissionCurrent {
            seq = message.seq
            total = (progress?.wpSum ?: 0).coerceIn(0, 65535).toUShort()
            missionState = MissionState.UNKNOWN.wrap()
            missionMode = 0.toUByte()
            missionId = (progress?.routeId ?: 0).toUInt()
            fenceId = 0u
            rallyPointsId = 0u
        })
        return true
    }

    // Shared dispatch for COMMAND_LONG and COMMAND_INT.
    // Mirrors Python oracle: _handle_command_int delegates to _handle_command_long.
    private fun handleBuiltinCommandLocked(
        connection: MavConnection,
        frame: MavFrame<out MavMessage<*>>,
        targetSystem: UByte,
        targetComponent: UByte,
        command: MavCmd?,
        param1: Float,
        param2: Float,
        param3: Float,
    ): Boolean {
        // Gate on owned components (autopilot/camera/gimbal), not just COMPONENT_ID.
        // QGC addresses camera commands to comp 100 and gimbal commands to comp 187
        // once it discovers those components from their heartbeats. Python's
        // _handle_command_long only checks target_system; we additionally accept the
        // specific component IDs this server emits heartbeats for.
        if (!isForOwnedComponent(targetSystem, targetComponent)) {
            return false
        }
        return when (command) {
            MavCmd.REQUEST_MESSAGE -> {
                handleRequestMessageLocked(connection, frame, param1.toInt())
                true
            }
            MavCmd.SET_MESSAGE_INTERVAL -> {
                val requestedMsg = param1.toInt()
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.SET_MESSAGE_INTERVAL, MavResult.ACCEPTED)
                // Emit one-shot discovery messages QGC probes for (mirrors Python oracle)
                when (requestedMsg) {
                    259 -> sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraInformation())
                    260 -> sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraSettings())
                    261 -> sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildStorageInformation())
                    262 -> sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
                    269 -> sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildVideoStreamInformation())
                    270 -> sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildVideoStreamStatus())
                    280 -> sendUnsignedV2Locked(connection, SYSTEM_ID, GIMBAL_COMPONENT_ID, buildGimbalManagerInformation())
                    281 -> sendUnsignedV2Locked(connection, SYSTEM_ID, GIMBAL_COMPONENT_ID, buildGimbalManagerStatus())
                    283 -> sendUnsignedV2Locked(connection, SYSTEM_ID, GIMBAL_COMPONENT_ID, buildGimbalDeviceInformation())
                }
                true
            }
            MavCmd.REQUEST_CAMERA_INFORMATION -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_CAMERA_INFORMATION, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraInformation())
                true
            }
            MavCmd.REQUEST_CAMERA_SETTINGS -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_CAMERA_SETTINGS, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraSettings())
                true
            }
            MavCmd.REQUEST_STORAGE_INFORMATION -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_STORAGE_INFORMATION, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildStorageInformation())
                true
            }
            MavCmd.REQUEST_CAMERA_CAPTURE_STATUS -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_CAMERA_CAPTURE_STATUS, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
                true
            }
            MavCmd.IMAGE_START_CAPTURE -> {
                val intervalS = param2
                val totalImages = param3.toInt()
                // Atom2 only supports single-photo capture (no burst/lapse)
                if (intervalS > 0f || totalImages > 1) {
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.IMAGE_START_CAPTURE, MavResult.UNSUPPORTED, CAMERA_COMPONENT_ID)
                    true
                } else if (!isStorageReadyForCapture()) {
                    // Refuse capture when the SD card is missing / unformatted so QGC
                    // surfaces a real error instead of silently swallowing the shot.
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.IMAGE_START_CAPTURE, MavResult.DENIED, CAMERA_COMPONENT_ID)
                    sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
                    true
                } else {
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.IMAGE_START_CAPTURE, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                    sendPotensicFrame?.invoke(WaypointProtocol.buildTakePhotoFrame(), "TAKE_PHOTO")
                    cameraImageCount++
                    // Single photo completes instantly — emit idle status
                    sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
                    true
                }
            }
            MavCmd.IMAGE_STOP_CAPTURE -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.IMAGE_STOP_CAPTURE, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                true
            }
            MavCmd.VIDEO_START_CAPTURE -> {
                val nowElapsedMs = elapsedRealtimeMs()
                if (cameraVideoStatus == VIDEO_CAPTURE_STATUS_RUNNING) {
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_START_CAPTURE, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                    sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
                    true
                } else if (!isStorageReadyForCapture()) {
                    // No usable SD card — refuse and let QGC surface the error.
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_START_CAPTURE, MavResult.DENIED, CAMERA_COMPONENT_ID)
                    sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
                    true
                } else if (nowElapsedMs < videoRestartBlockedUntilMs) {
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_START_CAPTURE, MavResult.TEMPORARILY_REJECTED, CAMERA_COMPONENT_ID)
                    sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
                    true
                } else {
                    if (cameraMode != CameraMode.VIDEO) {
                        val modeFrame = buildPotensicCameraModeFrame(CameraMode.VIDEO)
                        val modeSent = sendPotensicFrame?.invoke(modeFrame, "CAMERA_MODE") == true
                        if (!modeSent) {
                            sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_START_CAPTURE, MavResult.FAILED, CAMERA_COMPONENT_ID)
                            return true
                        }
                        cameraMode = CameraMode.VIDEO
                        markPendingCameraModeLocked(cameraMode)
                        cameraShutterSpdValue = coerceShutterValueForMode(cameraShutterSpdValue, cameraMode)
                        publishLocalCameraModeLocked(connection)
                        dispatchWbExposure()
                    }
                    val sent = sendPotensicFrame?.invoke(WaypointProtocol.buildRecordVideoFrame(start = true), "VIDEO_START_CAPTURE") == true
                    if (!sent) {
                        sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_START_CAPTURE, MavResult.FAILED, CAMERA_COMPONENT_ID)
                    } else {
                        beginPendingVideoCommandLocked(
                            command = MavCmd.VIDEO_START_CAPTURE,
                            targetSystem = frame.systemId,
                            targetComponent = frame.componentId,
                            desiredRunning = true,
                            connection = connection,
                        )
                        setLocalVideoCaptureStatusLocked(running = true, connection = connection)
                    }
                    true
                }
            }
            MavCmd.VIDEO_STOP_CAPTURE -> {
                if (cameraVideoStatus != VIDEO_CAPTURE_STATUS_RUNNING) {
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_STOP_CAPTURE, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                    sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
                    true
                } else {
                    val sent = sendPotensicFrame?.invoke(WaypointProtocol.buildRecordVideoFrame(start = false), "VIDEO_STOP_CAPTURE") == true
                    if (!sent) {
                        sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_STOP_CAPTURE, MavResult.FAILED, CAMERA_COMPONENT_ID)
                    } else {
                        videoRestartBlockedUntilMs = elapsedRealtimeMs() + CAMERA_VIDEO_RESTART_COOLDOWN_MS
                        beginPendingVideoCommandLocked(
                            command = MavCmd.VIDEO_STOP_CAPTURE,
                            targetSystem = frame.systemId,
                            targetComponent = frame.componentId,
                            desiredRunning = false,
                            connection = connection,
                        )
                        setLocalVideoCaptureStatusLocked(running = false, connection = connection)
                    }
                    true
                }
            }
            MavCmd.SET_CAMERA_ZOOM -> {
                val zoomType = param1.toInt()
                val zoomValue = param2
                // param1: zoom type, param2: zoom value, param3: target camera ID.
                // Python oracle accepts zoom and stores _camera_zoom_level.
                cameraZoomLevel = zoomValue
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.SET_CAMERA_ZOOM, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraSettings())
                true
            }
            MavCmd.SET_CAMERA_MODE -> {
                // MAV_CMD_SET_CAMERA_MODE: param1 is Target Camera ID, param2 is CAMERA_MODE.
                val mode = param2.toInt()
                val modeEntry = CameraMode.entries.firstOrNull { it.value == mode.toUInt() }
                if (modeEntry == null) {
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.SET_CAMERA_MODE, MavResult.UNSUPPORTED, CAMERA_COMPONENT_ID)
                    true
                } else {
                    val modeFrame = buildPotensicCameraModeFrame(modeEntry)
                    val sent = sendPotensicFrame?.invoke(modeFrame, "CAMERA_MODE") == true
                    if (!sent) {
                        sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.SET_CAMERA_MODE, MavResult.FAILED, CAMERA_COMPONENT_ID)
                    } else {
                        cameraMode = modeEntry
                        markPendingCameraModeLocked(cameraMode)
                        cameraShutterSpdValue = coerceShutterValueForMode(cameraShutterSpdValue, cameraMode)
                        sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.SET_CAMERA_MODE, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                        publishLocalCameraModeLocked(connection)
                        dispatchWbExposure()
                    }
                    true
                }
            }
            MavCmd.REQUEST_VIDEO_STREAM_INFORMATION -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_VIDEO_STREAM_INFORMATION, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildVideoStreamInformation())
                true
            }
            MavCmd.REQUEST_VIDEO_STREAM_STATUS -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_VIDEO_STREAM_STATUS, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildVideoStreamStatus())
                true
            }
            MavCmd.VIDEO_START_STREAMING -> {
                val streamId = param1.toInt()
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_START_STREAMING, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                true
            }
            MavCmd.VIDEO_STOP_STREAMING -> {
                val streamId = param1.toInt()
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.VIDEO_STOP_STREAMING, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
                true
            }
            MavCmd.DO_GIMBAL_MANAGER_PITCHYAW -> {
                // param1 = pitch deg (-90..0), param3 = pitch rate deg/s
                // param2 = yaw deg (0..360), param4 = yaw rate deg/s
                // param5 = gimbal device id (0=all)
                // Android currently implements the discrete preset path from the
                // Python oracle: 0 / -45 / -90 degrees -> direct cmd=0x0306 frame.
                // Arbitrary angle / rate control still needs the RC stick TX path.
                val pitch = param1.takeIf { it.isFinite() }
                val pitchRate = param3.takeIf { it.isFinite() }
                val preset = GimbalPresetControl.pickPreset(pitch)
                if (preset != null) {
                    val frameBytes = WaypointProtocol.buildGimbalPresetFrame(preset)
                    val sent = sendPotensicFrame?.invoke(frameBytes, "gimbal") == true
                    if (sent) {
                        sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.DO_GIMBAL_MANAGER_PITCHYAW, MavResult.ACCEPTED, GIMBAL_COMPONENT_ID)
                    } else {
                        sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.DO_GIMBAL_MANAGER_PITCHYAW, MavResult.FAILED, GIMBAL_COMPONENT_ID)
                    }
                } else {
                    sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.DO_GIMBAL_MANAGER_PITCHYAW, MavResult.ACCEPTED, GIMBAL_COMPONENT_ID)
                }
                true
            }
            MavCmd.DO_GIMBAL_MANAGER_CONFIGURE -> {
                // param1 = primary control sysid, param2 = primary control compid
                // param3 = secondary control sysid, param4 = secondary control compid
                // param5 = flags
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.DO_GIMBAL_MANAGER_CONFIGURE, MavResult.ACCEPTED, GIMBAL_COMPONENT_ID)
                true
            }
            else -> false
        }
    }

    // =========================================================================
    // Telemetry scheduler registration + builders
    // =========================================================================

    private fun registerTelemetryEmitters() {
        // Basic telemetry (already sent on connection; also rate-limited in scheduler)
        telemetryScheduler.register("sys_status", 1000) { conn, snap ->
            sendUnsignedV2Locked(conn, buildSysStatus(snap.gps, snap.flightState))
        }
        telemetryScheduler.register("gps_raw_int", 200) { conn, snap ->
            sendUnsignedV2Locked(conn, buildGpsRawInt(snap.gps, snap.flightState))
        }
        telemetryScheduler.register("global_position_int", 200) { conn, snap ->
            sendUnsignedV2Locked(conn, buildGlobalPositionInt(snap.gps))
        }

        // HOME_POSITION — once-only, guard fires when home is newly captured
        telemetryScheduler.register("home_position", 1000,
            guard = { homePositionCaptured && homePosition != null }) { conn, _ ->
            homePosition?.let { sendUnsignedV2Locked(conn, buildHomePosition(it)) }
        }

        // VFR_HUD (~5 Hz)
        telemetryScheduler.register("vfr_hud", 200,
            guard = { it.gps != null }) { conn, snap ->
            sendUnsignedV2Locked(conn, buildVfrHud(snap.gps, snap.flightState))
        }

        // EXTENDED_SYS_STATE (~2 Hz)
        telemetryScheduler.register("extended_sys_state", 500,
            guard = { it.flightState != null }) { conn, snap ->
            snap.flightState?.let { sendUnsignedV2Locked(conn, buildExtendedSysState(it)) }
        }

        // SYSTEM_TIME (~1 Hz)
        telemetryScheduler.register("system_time", 1000) { conn, _ ->
            sendUnsignedV2Locked(conn, buildSystemTime())
        }

        // DISTANCE_SENSOR (~10 Hz) — TOF downward-facing infrared
        telemetryScheduler.register("distance_sensor", 100,
            guard = { it.geo?.tofHeightM?.let { h -> h > 0 } == true }) { conn, snap ->
            snap.geo?.let { sendUnsignedV2Locked(conn, buildDistanceSensor(it)) }
        }

        // ATTITUDE (~10 Hz) — roll/pitch from GPS frame, yaw from heading
        telemetryScheduler.register("attitude", 100,
            guard = { it.gps != null }) { conn, snap ->
            snap.gps?.let { sendUnsignedV2Locked(conn, buildAttitude(it)) }
        }

        // NAV_CONTROLLER_OUTPUT (~5 Hz) — nav bearing, WP distance
        telemetryScheduler.register("nav_controller_output", 200,
            guard = { it.gps != null }) { conn, snap ->
            snap.gps?.let { sendUnsignedV2Locked(conn, buildNavControllerOutput(it, snap.flightState)) }
        }

        // BATTERY_STATUS from BatteryData per-cell (~1 Hz, chid=0)
        // GPS batteryPct used as fallback when BatteryData.remainPct is 0 (truncated frame).
        telemetryScheduler.register("battery_status_cells", 1000,
            guard = { it.battery != null }) { conn, snap ->
            snap.battery?.let { sendUnsignedV2Locked(conn, buildBatteryStatusCells(it, gps = snap.gps, chid = 0)) }
        }

        // BATTERY_STATUS for RC (remote controller) battery (~1 Hz, chid=1)
        telemetryScheduler.register("rc_battery_status", 1000,
            guard = { it.gps != null && it.gps!!.remoteVoltage > 0 }) { conn, snap ->
            snap.gps?.let { sendUnsignedV2Locked(conn, buildRcBatteryStatus(it, chid = 1)) }
        }

        // SCALED_IMU (~10 Hz) — gyro + compass from geo frame, zero accelerometer
        telemetryScheduler.register("scaled_imu", 100,
            guard = { it.geo != null }) { conn, snap ->
            snap.geo?.let { sendUnsignedV2Locked(conn, buildScaledImu(it)) }
        }

        // RC_CHANNELS (~10 Hz) — live stick values from RCStickValues telemetry
        telemetryScheduler.register("rc_channels", 100,
            guard = { it.rcSticks != null }) { conn, snap ->
            snap.rcSticks?.let { sendUnsignedV2Locked(conn, buildRcChannels(it)) }
        }

        // ESC_TELEMETRY_1_TO_4 (~5 Hz) — per-motor RPM + current from FlightRevLog
        telemetryScheduler.register("esc_telemetry_1_to_4", 200,
            guard = { it.flightRevLog != null }) { conn, snap ->
            snap.flightRevLog?.let { sendUnsignedV2Locked(conn, buildEscTelemetry(it)) }
        }

        // VIDEO_STREAM_INFORMATION
        // We used to emit at 5s intervals "mirroring Python video_info_interval",
        // but QGC treats every VIDEO_STREAM_INFORMATION as a full "Configure
        // stream" call (see qgc.log: `Received VIDEO_STREAM_INFORMATION` ->
        // `Configure stream (videoContent):` every 5s). Even when the URI is
        // unchanged, this periodically perturbs QGC's GStreamer video sink and
        // produces visible pixelize/smear artifacts on decoded video while the
        // same RTSP stream plays cleanly in ffplay (which never sees these
        // MAVLink messages). Slow to 60s so QGC still auto-discovers the RTSP
        // stream if it missed the initial one, but the periodic reconfigure
        // pressure is much lower. REQUEST_MESSAGE for msg_id 269 is still
        // handled directly by the command path.
        telemetryScheduler.register("video_stream_information", 60_000) { conn, _ ->
            sendUnsignedV2Locked(conn, SYSTEM_ID, CAMERA_COMPONENT_ID, buildVideoStreamInformation())
        }

        // VIDEO_STREAM_STATUS — same reasoning as VIDEO_STREAM_INFORMATION.
        telemetryScheduler.register("video_stream_status", 60_000) { conn, _ ->
            sendUnsignedV2Locked(conn, SYSTEM_ID, CAMERA_COMPONENT_ID, buildVideoStreamStatus())
        }

        // ONBOARD_COMPUTER_STATUS — camera module temperature (payload computer type=6).
        telemetryScheduler.register("onboard_computer_status", 1000,
            guard = { it.cameraThermal != null }) { conn, snap ->
            snap.cameraThermal?.let { thermal ->
                sendUnsignedV2Locked(conn, SYSTEM_ID, COMPONENT_ID, buildOnboardComputerStatus(thermal))
            }
        }
    }

    // -- HOME_POSITION --
    private fun buildHomePosition(gps: GpsTelemetryLite): HomePosition {
        return HomePosition {
            latitude = (gps.latitudeDeg * 1e7).roundToInt()
            longitude = (gps.longitudeDeg * 1e7).roundToInt()
            altitude = if (gps.altitudeM >= 0) (gps.altitudeM * 1000.0).roundToInt() else 0
            x = 0f
            y = 0f
            z = 0f
            q = listOf(1f, 0f, 0f, 0f)
            approachX = 0f
            approachY = 0f
            approachZ = 0f
            timeUsec = (System.currentTimeMillis() * 1000L).toULong()
        }
    }

    // -- GIMBAL_MANAGER_INFORMATION --
    private fun buildGimbalManagerInformation(): GimbalManagerInformation {
        return GimbalManagerInformation {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            capFlags = listOf(
                GimbalManagerCapFlags.HAS_PITCH_AXIS,
                GimbalManagerCapFlags.HAS_RC_INPUTS,
            ).wrap()
            gimbalDeviceId = 1.toUByte()
            rollMin = 0f
            rollMax = 0f
            pitchMin = -90f
            pitchMax = 0f
            yawMin = 0f
            yawMax = 0f
        }
    }

    // -- GIMBAL_DEVICE_INFORMATION --
    private fun buildGimbalDeviceInformation(): GimbalDeviceInformation {
        return GimbalDeviceInformation {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            vendorName = "Potensic"
            modelName = "Atom2 Gimbal"
            customName = "Main Gimbal"
            firmwareVersion = 0.toUInt()
            hardwareVersion = 0.toUInt()
            uid = 1uL
            capFlags = listOf(
                GimbalDeviceCapFlags.HAS_PITCH_AXIS,
                GimbalDeviceCapFlags.HAS_RC_INPUTS,
            ).wrap()
            customCapFlags = 0.toUShort()
            rollMin = 0f
            rollMax = 0f
            pitchMin = -90f
            pitchMax = 0f
            yawMin = 0f
            yawMax = 0f
            gimbalDeviceId = 1.toUByte()
        }
    }

    // -- GIMBAL_DEVICE_ATTITUDE_STATUS --
    private fun buildGimbalDeviceAttitudeStatus(gimbal: GimbalStateLite): GimbalDeviceAttitudeStatus {
        val failure = if (gimbal.errorStatus != 0) {
            listOf(GimbalDeviceErrorFlags.AT_PITCH_LIMIT).wrap()
        } else {
            emptyList<GimbalDeviceErrorFlags>().wrap()
        }
        return GimbalDeviceAttitudeStatus {
            targetSystem = 0.toUByte()
            targetComponent = 0.toUByte()
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            flags = listOf(GimbalDeviceFlags.YAW_IN_VEHICLE_FRAME).wrap()
            q = eulerToQuaternion(gimbal.roll, gimbal.pitch, gimbal.yaw)
            angularVelocityX = Math.toRadians(gimbal.rollSpeed.toDouble()).toFloat()
            angularVelocityY = Math.toRadians(gimbal.pitchSpeed.toDouble()).toFloat()
            angularVelocityZ = Math.toRadians(gimbal.yawSpeed.toDouble()).toFloat()
            failureFlags = failure
            deltaYaw = 0f
            deltaYawVelocity = 0f
            gimbalDeviceId = 1.toUByte()
        }
    }

    // Euler angles (degrees) -> MAVLink quaternion order [w, x, y, z].
    // Mirrors Python tx.py:_euler_to_quaternion.
    private fun eulerToQuaternion(rollDeg: Double, pitchDeg: Double, yawDeg: Double): List<Float> {
        val roll = Math.toRadians(rollDeg) * 0.5
        val pitch = Math.toRadians(pitchDeg) * 0.5
        val yaw = Math.toRadians(yawDeg) * 0.5
        val cr = Math.cos(roll)
        val sr = Math.sin(roll)
        val cp = Math.cos(pitch)
        val sp = Math.sin(pitch)
        val cy = Math.cos(yaw)
        val sy = Math.sin(yaw)
        return listOf(
            (cr * cp * cy + sr * sp * sy).toFloat(),
            (sr * cp * cy - cr * sp * sy).toFloat(),
            (cr * sp * cy + sr * cp * sy).toFloat(),
            (cr * cp * sy - sr * sp * cy).toFloat(),
        )
    }

    // -- GIMBAL_MANAGER_STATUS --
    private fun buildGimbalManagerStatus(): GimbalManagerStatus {
        return GimbalManagerStatus {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            flags = emptyList<GimbalManagerFlags>().wrap()
            gimbalDeviceId = 1.toUByte()
            primaryControlSysid = 0.toUByte()
            primaryControlCompid = 0.toUByte()
            secondaryControlSysid = 0.toUByte()
            secondaryControlCompid = 0.toUByte()
        }
    }

    // -- CAMERA_INFORMATION --
    private fun buildCameraInformation(): CameraInformation {
        return CameraInformation {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            vendorName = "Potensic".toByteArray().map { it.toUByte() }
            modelName = "Atom2 Camera".toByteArray().map { it.toUByte() }
            firmwareVersion = 0.toUInt()
            focalLength = 4.2f
            sensorSizeH = 6.17f
            sensorSizeV = 4.55f
            resolutionH = 4000.toUShort()
            resolutionV = 3000.toUShort()
            lensId = 0.toUByte()
            flags = listOf(
                CameraCapFlags.HAS_VIDEO_STREAM,
                CameraCapFlags.HAS_MODES,
                CameraCapFlags.CAPTURE_IMAGE,
                CameraCapFlags.CAPTURE_VIDEO,
            ).wrap()
            camDefinitionVersion = CameraDefinition.DEFINITION_VERSION.toUShort()
            camDefinitionUri = CameraDefinition.MAVFTP_URI
            gimbalDeviceId = 1.toUByte()
        }
    }

    // -- CAMERA_SETTINGS --
    private fun buildCameraSettings(): CameraSettings {
        return CameraSettings {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            modeId = cameraMode.wrap()
            zoomlevel = cameraZoomLevel
            focuslevel = 0f
        }
    }

    // -- CAMERA_CAPTURE_STATUS --
    private fun buildCameraCaptureStatus(): CameraCaptureStatus {
        val nowElapsedMs = elapsedRealtimeMs()
        val recordingTimeMs = if (cameraVideoStatus == VIDEO_CAPTURE_STATUS_RUNNING) {
            val startedAt = cameraRecordingStartElapsedMs ?: nowElapsedMs
            (nowElapsedMs - startedAt).coerceAtLeast(0L).toUInt()
        } else {
            0u
        }
        // MAVLink spec: available_capacity is MiB, NaN when unknown.  With no
        // usable SD card the capacity is a real 0; with a ready card the drone
        // does not report MiB to us, so surface NaN instead of a magic sentinel.
        val availableCapacity = if (isStorageReadyForCapture()) Float.NaN else 0f
        return CameraCaptureStatus {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            imageStatus = cameraImageStatus.toUByte()
            videoStatus = cameraVideoStatus.toUByte()
            imageInterval = 0f
            this.recordingTimeMs = recordingTimeMs
            this.availableCapacity = availableCapacity
            imageCount = cameraImageCount
        }
    }

    // -- STORAGE_INFORMATION --
    private fun buildStorageInformation(): StorageInformation {
        return StorageInformation {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            storageId = 1.toUByte()
            storageCount = 1.toUByte()
            status = storageStatusForSdState(cameraSdCardStateCode).wrap()
            totalCapacity = 0f
            usedCapacity = 0f
            availableCapacity = 0f
            readSpeed = 0f
            writeSpeed = 0f
            type = StorageType.UNKNOWN.wrap()
            name = "internal"
        }
    }

    // -- VIDEO_STREAM_INFORMATION --
    // Field values mirror the Python oracle (emit_video_stream_information).
    // The URI is supplied by PhoneVideoController once the RTSP server/pipeline
    // is ready; before then it is empty, but the stream record is still emitted
    // so QGC can discover that a stream exists and refresh later.
    private fun buildVideoStreamInformation(): VideoStreamInformation {
        val uri = videoStreamUriProvider().orEmpty()
        return VideoStreamInformation {
            streamId = 1.toUByte()
            count = 1.toUByte()
            type = VideoStreamType.RTSP.wrap()
            flags = listOf(VideoStreamStatusFlags.RUNNING).wrap()
            framerate = 30f
            resolutionH = 1920.toUShort()
            resolutionV = 1080.toUShort()
            bitrate = 4000.toUInt()
            rotation = 0.toUShort()
            hfov = 0.toUShort()
            name = "Atom2 Camera"
            this.uri = uri
            encoding = VideoStreamEncoding.H264.wrap()
            // This is a real MAVLink camera component (compid=100), not an
            // autopilot-attached proxied camera, so camera_device_id must be 0.
            cameraDeviceId = 0.toUByte()
        }
    }

    // -- ONBOARD_COMPUTER_STATUS --
    private fun buildOnboardComputerStatus(thermal: CameraThermalLite): OnboardComputerStatus {
        return OnboardComputerStatus {
            type = 6.toUByte() // MAV_COMP_TYPE_PAYLOAD
            temperatureBoard = thermal.camTempC.coerceIn(-128, 127).toByte()
            temperatureCore = List(8) { idx ->
                if (idx == 0) thermal.sensorTempC.coerceIn(-128, 127).toByte() else 127.toByte()
            }
            // Remaining fields left at defaults (0/invalid).
        }
    }

    // -- VIDEO_STREAM_STATUS --
    private fun buildVideoStreamStatus(): VideoStreamStatus {
        return VideoStreamStatus {
            streamId = 1.toUByte()
            flags = listOf(VideoStreamStatusFlags.RUNNING).wrap()
            framerate = 30f
            resolutionH = 1920.toUShort()
            resolutionV = 1080.toUShort()
            bitrate = 0.toUInt()
            rotation = 0.toUShort()
            hfov = 0.toUShort()
            // See VIDEO_STREAM_INFORMATION.cameraDeviceId.
            cameraDeviceId = 0.toUByte()
        }
    }

    // -- VFR_HUD --
    private fun buildVfrHud(gps: GpsTelemetryLite?, flightState: FlightStateLite?): VfrHud {
        val groundspeedMs = gps?.horizSpeedMs ?: 0.0
        val headingDeg = gps?.headingDeg ?: 0.0
        val altitudeM = if (gps != null && gps.altitudeM >= 0) gps.altitudeM else 0.0
        val climbRateMs = gps?.vertSpeedMs ?: 0.0
        return VfrHud {
            // Airspeed is not available from Potensic telemetry; use groundspeed as fallback.
            airspeed = kotlin.math.abs(groundspeedMs).toFloat()
            groundspeed = kotlin.math.abs(groundspeedMs).toFloat()
            // VFR_HUD.heading is degrees 0-360 (NOT centidegrees). Mirrors tx.py:emit_vfr_hud.
            this.heading = (headingDeg.roundToInt() % 360).toShort()
            throttle = 0.toUShort()  // Potensic does not expose throttle percentage
            this.alt = altitudeM.toFloat()
            this.climb = climbRateMs.toFloat()
        }
    }

    // -- EXTENDED_SYS_STATE --
    // Landed-state priority mirrors tx.py:emit_extended_sys_state.
    private fun buildExtendedSysState(flightState: FlightStateLite): ExtendedSysState {
        val landedState = when {
            flightState.landing -> MavLandedState.LANDING.wrap()
            flightState.takingOff -> MavLandedState.TAKEOFF.wrap()
            flightState.flying || flightState.returningHome -> MavLandedState.IN_AIR.wrap()
            flightState.unlocked -> MavLandedState.ON_GROUND.wrap()
            else -> MavLandedState.UNDEFINED.wrap()
        }
        return ExtendedSysState {
            vtolState = MavVtolState.MC.wrap()  // Multicopter (matches Python)
            this.landedState = landedState
        }
    }

    // -- SYSTEM_TIME --
    // -- ESC_TELEMETRY_1_TO_4 --
    // Mirrors tx.py:emit_esc_telemetry (per-motor RPM + current, zero temp/voltage).
    private fun buildEscTelemetry(log: FlightRevLogLite): EscTelemetry1To4 {
        val rpm = log.escRpm.map { _clampU16(it).toUShort() }
        val current = log.escCurrentA.map { _clampU16((it * 100.0).roundToInt()).toUShort() }
        val zeros = List(4) { 0.toUShort() }
        return EscTelemetry1To4 {
            temperature = List(4) { 0.toUByte() }
            voltage = zeros
            this.current = current
            totalcurrent = zeros
            this.rpm = rpm
            count = zeros
        }
    }

    // -- RC_CHANNELS --
    // Mirrors tx.py:emit_rc_channels_from_telemetry.
    // Potensic stick mapping: right_lr→chan1(roll), right_ud→chan2(pitch),
    //   left_ud→chan3(throttle), left_lr→chan4(yaw), left_wheel→chan5, right_wheel→chan6.
    private fun buildRcChannels(sticks: RCStickValuesLite): RcChannels {
        return RcChannels {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            chancount = 6.toUByte()
            chan1Raw = _clampU16(sticks.rightLr).toUShort()
            chan2Raw = _clampU16(sticks.rightUd).toUShort()
            chan3Raw = _clampU16(sticks.leftUd).toUShort()
            chan4Raw = _clampU16(sticks.leftLr).toUShort()
            chan5Raw = _clampU16(sticks.leftWheel).toUShort()
            chan6Raw = _clampU16(sticks.rightWheel).toUShort()
            chan7Raw = 0.toUShort()
            chan8Raw = 0.toUShort()
            chan9Raw = 0.toUShort()
            chan10Raw = 0.toUShort()
            chan11Raw = 0.toUShort()
            chan12Raw = 0.toUShort()
            chan13Raw = 0.toUShort()
            chan14Raw = 0.toUShort()
            chan15Raw = 0.toUShort()
            chan16Raw = 0.toUShort()
            chan17Raw = 0.toUShort()
            chan18Raw = 0.toUShort()
            rssi = 0.toUByte()
        }
    }

    private fun _clampU16(v: Int): Int = v.coerceIn(0, 65535)

    // -- SCALED_IMU --
    // Mirrors tx.py:emit_scaled_imu (gyro + compass, zero accelerometer).
    private fun buildScaledImu(geo: GeoTelemetryLite): ScaledImu {
        return ScaledImu {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            xacc = 0.toShort()
            yacc = 0.toShort()
            zacc = 0.toShort()
            xgyro = geo.gyroX.coerceIn(-32768, 32767).toShort()
            ygyro = geo.gyroY.coerceIn(-32768, 32767).toShort()
            zgyro = geo.gyroZ.coerceIn(-32768, 32767).toShort()
            xmag = geo.compassX.toInt().coerceIn(-32768, 32767).toShort()
            ymag = geo.compassY.toInt().coerceIn(-32768, 32767).toShort()
            zmag = geo.compassZ.toInt().coerceIn(-32768, 32767).toShort()
            temperature = 0.toShort()
        }
    }

    // -- BATTERY_STATUS (per-cell, chid=0) --
    // Mirrors tx.py:emit_battery_status_cells.
    // GPS batteryPct used as fallback when BatteryData.remainPct is 0 (truncated frame when grounded).
    private fun buildBatteryStatusCells(battery: BatteryDataLite, gps: GpsTelemetryLite?, chid: Int): BatteryStatus {
        val cells = listOf(
            if (battery.cell1V > 0) (battery.cell1V * 1000).roundToInt().toUShort() else 0xFFFF.toUShort(),
            if (battery.cell2V > 0) (battery.cell2V * 1000).roundToInt().toUShort() else 0xFFFF.toUShort(),
            if (battery.cell3V > 0) (battery.cell3V * 1000).roundToInt().toUShort() else 0xFFFF.toUShort(),
            if (battery.cell4V > 0) (battery.cell4V * 1000).roundToInt().toUShort() else 0xFFFF.toUShort(),
        )
        val voltages = cells + List(6) { 0xFFFF.toUShort() }
        val currentCa = if (battery.currentMa > 0) battery.currentMa / 10 else -1
        // BatteryData.remainPct is only in full 27B frames; fall back to GPS batteryPct.
        val remaining = if (battery.remainPct > 0) battery.remainPct
                        else gps?.batteryPct ?: -1
        return BatteryStatus {
            id = chid.toUByte()
            batteryFunction = MavBatteryFunction.UNKNOWN.wrap()
            type = MavBatteryType.UNKNOWN.wrap()
            temperature = 32767.toShort() // INT16_MAX = unknown
            this.voltages = voltages
            currentBattery = currentCa.toShort()
            currentConsumed = -1
            energyConsumed = -1
            batteryRemaining = remaining.toByte()
            // Drone reports remainTimeMin in telemetry; QGC expects seconds.
            timeRemaining = if (battery.remainTimeMin > 0) battery.remainTimeMin * 60 else -1
        }
    }

    // -- BATTERY_STATUS for RC (remote controller) --
    // Mirrors tx.py:emit_rc_battery_status.
    // Only voltage is available (1S LiPo, ~4.0-4.2V); no current, no percentage.
    private fun buildRcBatteryStatus(gps: GpsTelemetryLite, chid: Int): BatteryStatus {
        val voltageMv = (gps.remoteVoltage * 1000).roundToInt()
        return BatteryStatus {
            id = chid.toUByte()
            batteryFunction = MavBatteryFunction.UNKNOWN.wrap()
            type = MavBatteryType.UNKNOWN.wrap()
            temperature = 32767.toShort() // INT16_MAX = unknown
            voltages = listOf(voltageMv.toUShort()) + List(9) { 0xFFFF.toUShort() }
            currentBattery = (-1).toShort() // unknown
            currentConsumed = -1
            energyConsumed = -1
            batteryRemaining = (-1).toByte() // unknown
        }
    }

    // -- ATTITUDE --
    // Mirrors tx.py:emit_attitude (roll/pitch/yaw in radians).
    private fun buildAttitude(gps: GpsTelemetryLite): Attitude {
        return Attitude {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            this.roll = Math.toRadians(gps.rollDeg).toFloat()
            this.pitch = Math.toRadians(gps.pitchDeg).toFloat()
            this.yaw = Math.toRadians(gps.headingDeg).toFloat()
            rollspeed = 0f
            pitchspeed = 0f
            yawspeed = 0f
        }
    }

    // -- NAV_CONTROLLER_OUTPUT --
    // Mirrors tx.py:emit_nav_controller_output.
    private fun buildNavControllerOutput(gps: GpsTelemetryLite, flightState: FlightStateLite?): NavControllerOutput {
        val heading = (gps.headingDeg.roundToInt() % 360).toShort()
        val homeDistM = gps.distFromHomeM
        val isReturning = flightState?.returningHome == true
        return NavControllerOutput {
            navRoll = 0f
            navPitch = 0f
            this.navBearing = heading
            targetBearing = if (isReturning) heading else 0.toShort()
            wpDist = if (isReturning) homeDistM.roundToInt().toUShort() else 0.toUShort()
            altError = 0f
            aspdError = 0f
            xtrackError = 0f
        }
    }

    // -- DISTANCE_SENSOR --
    // Mirrors tx.py:emit_distance_sensor (infrared, downward-facing TOF).
    private fun buildDistanceSensor(geo: GeoTelemetryLite): DistanceSensor {
        val currentDistanceMm = (geo.tofHeightM * 1000).roundToInt()
        return DistanceSensor {
            timeBootMs = (System.currentTimeMillis() and 0xFFFFFFFFL).toUInt()
            minDistance = 200.toUShort()   // typical TOF near limit (mm)
            maxDistance = 10000.toUShort() // typical TOF range (mm)
            this.currentDistance = currentDistanceMm.toUShort()
            this.type = MavDistanceSensor.INFRARED.wrap()
            id = 0.toUByte()
            // Mirror the Python oracle's literal wire value 4 (= YAW_180). NOTE: tx.py's
            // comment claims "PITCH_90 (downward)" but it actually emits 4; PITCH_90 is 24.
            // We match the QGC-validated oracle byte rather than the comment.
            orientation = MavSensorOrientation.MAV_SENSOR_ROTATION_YAW_180.wrap()
            covariance = 0.toUByte()  // unknown
            horizontalFov = 0f      // unknown
            verticalFov = 0f        // unknown
            quaternion = listOf(0f, 0f, 0f, 0f)
            signalQuality = 255.toUByte() // unknown
        }
    }

    private fun buildSystemTime(): SystemTime {
        val nowMs = System.currentTimeMillis()
        return SystemTime {
            timeUnixUsec = (nowMs * 1000L).toULong()
            timeBootMs = (nowMs and 0xFFFFFFFFL).toUInt()
        }
    }

    private fun handleRequestMessageLocked(connection: MavConnection, frame: MavFrame<out MavMessage<*>>, requestedMsg: Int) {
        when (requestedMsg) {
            148 -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, AutopilotVersion {
                    capabilities = listOf(
                        MavProtocolCapability.MISSION_FLOAT,
                        MavProtocolCapability.PARAM_FLOAT,
                        MavProtocolCapability.MISSION_INT,
                        MavProtocolCapability.COMMAND_INT,
                        MavProtocolCapability.MAVLINK2,
                        MavProtocolCapability.COMPONENT_IMPLEMENTS_GIMBAL_MANAGER,
                    ).wrap()
                    flightSwVersion = BRIDGE_SW_VERSION
                    middlewareSwVersion = BRIDGE_SW_VERSION
                    osSwVersion = BRIDGE_SW_VERSION
                    boardVersion = BRIDGE_SW_VERSION
                    flightCustomVersion = zeroBytes(8)
                    middlewareCustomVersion = zeroBytes(8)
                    osCustomVersion = zeroBytes(8)
                    vendorId = 1u.toUShort()
                    productId = 1u.toUShort()
                    uid = 0uL
                    uid2 = zeroBytes(18)
                })
            }
            300 -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, ProtocolVersion {
                    version = 200u.toUShort()
                    minVersion = 100u.toUShort()
                    maxVersion = 200u.toUShort()
                    specVersionHash = zeroBytes(8)
                    libraryVersionHash = zeroBytes(8)
                })
            }
            // -- Gimbal discovery messages --
            280 -> { // GIMBAL_MANAGER_INFORMATION
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, GIMBAL_COMPONENT_ID, buildGimbalManagerInformation())
            }
            281 -> { // GIMBAL_MANAGER_STATUS
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, GIMBAL_COMPONENT_ID, buildGimbalManagerStatus())
            }
            283 -> { // GIMBAL_DEVICE_INFORMATION
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, GIMBAL_COMPONENT_ID, buildGimbalDeviceInformation())
            }
            // -- Camera discovery messages --
            259 -> { // CAMERA_INFORMATION
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraInformation())
            }
            260 -> { // CAMERA_SETTINGS
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraSettings())
            }
            261 -> { // STORAGE_INFORMATION
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildStorageInformation())
            }
            262 -> { // CAMERA_CAPTURE_STATUS
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
            }
            269 -> { // VIDEO_STREAM_INFORMATION
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildVideoStreamInformation())
            }
            270 -> { // VIDEO_STREAM_STATUS
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.ACCEPTED)
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildVideoStreamStatus())
            }
            else -> {
                sendCommandAckLocked(connection, frame.systemId, frame.componentId, MavCmd.REQUEST_MESSAGE, MavResult.UNSUPPORTED)
            }
        }
    }

    private fun handleParamRequestListLocked(connection: MavConnection, message: ParamRequestList): Boolean {
        if (!isForLocalTarget(message.targetSystem, message.targetComponent)) {
            return false
        }
        compatibilityParameters.all().forEach { sendParamValueLocked(connection, it) }
        return true
    }

    private fun handleParamRequestReadLocked(connection: MavConnection, message: ParamRequestRead): Boolean {
        if (!isForLocalTarget(message.targetSystem, message.targetComponent)) {
            return false
        }
        val param = compatibilityParameters.resolve(message.paramIndex.toInt(), message.paramId) ?: return true
        sendParamValueLocked(connection, param)
        return true
    }

    private fun handleParamSetLocked(connection: MavConnection, message: ParamSet): Boolean {
        if (!isForLocalTarget(message.targetSystem, message.targetComponent)) {
            return false
        }
        val param = compatibilityParameters.applySet(message.paramId, message.paramValue) ?: return true
        val echoValue = if (param.name == "RTL_ALT") param.value else null
        sendParamValueLocked(connection, param, echoValue)
        return true
    }

    private fun handleFileTransferProtocolLocked(
        connection: MavConnection,
        frame: MavFrame<out MavMessage<*>>,
        message: FileTransferProtocol,
    ): Boolean {
        if (!isForOwnedComponent(message.targetSystem, message.targetComponent)) {
            return false
        }
        val payload = message.payload.map { it.toByte() }.toByteArray()
        if (payload.size < 12) {
            return true
        }
        val session = payload[2]
        val opcode = payload[3].toInt() and 0xFF
        val size = payload[4].toInt() and 0xFF
        // MAVFTP: reply sequence number must be request seq + 1.
        // QGC discards replies with a stale seq as "old packets".
        val reqSeq = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
        val replySeq = (reqSeq + 1) and 0xFFFF
        val replySeqLo = (replySeq and 0xFF).toByte()
        val replySeqHi = ((replySeq ushr 8) and 0xFF).toByte()

        when {
            opcode == MAVFTP_OPCODE_OPEN_FILE_RO -> {
                // Path is a C string starting at offset 12, length = size
                val pathBytes = payload.copyOfRange(12, minOf(12 + size, payload.size))
                val path = pathBytes.takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8).trimStart('/')
                if (path == MAVFTP_FILE_NAME) {
                    val fileData = CameraDefinition.XML_BYTES
                    mavftpOpenFiles[session] = fileData
                    // ACK: size=4, data = file size (uint32 LE)
                    val reply = ByteArray(251)
                    reply[0] = replySeqLo; reply[1] = replySeqHi
                    reply[2] = session
                    reply[3] = MAVFTP_OPCODE_ACK.toByte()
                    reply[4] = 4  // size of data payload (4 bytes = uint32 file size)
                    reply[5] = opcode.toByte()  // req_opcode
                    reply[6] = 0; reply[7] = 0
                    // Offset field (8-11) = 0
                    // File size goes in DATA field (offset 12-15), not offset field
                    val fileSize = fileData.size
                    reply[12] = (fileSize and 0xFF).toByte()
                    reply[13] = ((fileSize ushr 8) and 0xFF).toByte()
                    reply[14] = ((fileSize ushr 16) and 0xFF).toByte()
                    reply[15] = ((fileSize ushr 24) and 0xFF).toByte()
                    sendMavftpReply(connection, frame, message, reply)
                } else {
                    sendMavftpNak(connection, frame, message, payload, opcode, MAVFTP_ERROR_FILE_NOT_FOUND)
                }
            }
            opcode == MAVFTP_OPCODE_TERMINATE_SESSION -> {
                mavftpOpenFiles.remove(session)
                val reply = ByteArray(251)
                reply[0] = replySeqLo; reply[1] = replySeqHi
                reply[2] = session
                reply[3] = MAVFTP_OPCODE_ACK.toByte()
                reply[4] = 0
                reply[5] = opcode.toByte()
                sendMavftpReply(connection, frame, message, reply)
            }
            opcode == MAVFTP_OPCODE_READ ||
                opcode == MAVFTP_OPCODE_BURST_READ ||
                mavftpOpenFiles.containsKey(session) -> {
                // QGC uses Burst Read for camera-definition downloads.  Some
                // QGC/FTP variants use different numeric read-like opcodes, so
                // once a valid session is open for our single static file, treat
                // any non-OPEN/non-TERMINATE opcode as a read request.
                val fileData = mavftpOpenFiles[session]
                if (fileData == null) {
                    sendMavftpNak(connection, frame, message, payload, opcode, MAVFTP_ERROR_FILE_NOT_FOUND)
                } else {
                    val offset = ((payload[8].toInt() and 0xFF)) or
                        ((payload[9].toInt() and 0xFF) shl 8) or
                        ((payload[10].toInt() and 0xFF) shl 16) or
                        ((payload[11].toInt() and 0xFF) shl 24)
                    if (offset >= fileData.size) {
                        // QGC keeps issuing Burst Read at exactly EOF until the
                        // server returns NAK/EOF. A zero-length ACK causes an
                        // infinite read loop.
                        sendMavftpNak(connection, frame, message, payload, opcode, MAVFTP_ERROR_EOF)
                    } else {
                        val maxRead = 239  // max data bytes in FTP payload
                        val end = minOf(offset + maxRead, fileData.size)
                        val chunk = fileData.copyOfRange(offset, end)
                        val reply = ByteArray(251)
                        reply[0] = replySeqLo; reply[1] = replySeqHi
                        reply[2] = session
                        reply[3] = MAVFTP_OPCODE_ACK.toByte()
                        reply[4] = chunk.size.toByte()  // size = bytes read
                        reply[5] = opcode.toByte()  // req_opcode
                        // We send a single chunk per request, so mark every burst
                        // response complete. QGC will request the next offset.
                        reply[6] = 1  // burstComplete
                        reply[7] = 0
                        // Echo offset
                        reply[8] = (offset and 0xFF).toByte()
                        reply[9] = ((offset ushr 8) and 0xFF).toByte()
                        reply[10] = ((offset ushr 16) and 0xFF).toByte()
                        reply[11] = ((offset ushr 24) and 0xFF).toByte()
                        chunk.copyInto(reply, 12)
                        sendMavftpReply(connection, frame, message, reply)
                    }
                }
            }
            else -> {
                sendMavftpNak(connection, frame, message, payload, opcode, MAVFTP_ERROR_UNKNOWN_COMMAND)
            }
        }
        return true
    }

    private fun sendMavftpReply(
        connection: MavConnection,
        frame: MavFrame<out MavMessage<*>>,
        message: FileTransferProtocol,
        reply: ByteArray,
    ) {
        // Reply from the component QGC addressed the request to (e.g. 100 for
        // camera MAVFTP). QGC's FTPManager matches ACKs by source component.
        val replyComponentId = if (message.targetComponent == 0.toUByte()) {
            COMPONENT_ID
        } else {
            message.targetComponent
        }
        sendUnsignedV2Locked(connection, SYSTEM_ID, replyComponentId, FileTransferProtocol {
            targetNetwork = message.targetNetwork
            targetSystem = frame.systemId
            targetComponent = frame.componentId
            this.payload = reply.map { it.toUByte() }
        })
    }

    private fun sendMavftpNak(
        connection: MavConnection,
        frame: MavFrame<out MavMessage<*>>,
        message: FileTransferProtocol,
        requestPayload: ByteArray,
        reqOpcode: Int,
        errorCode: Int,
    ) {
        val reqSeq = (requestPayload.getOrElse(0) { 0 }.toInt() and 0xFF) or
            ((requestPayload.getOrElse(1) { 0 }.toInt() and 0xFF) shl 8)
        val replySeq = (reqSeq + 1) and 0xFFFF
        val reply = ByteArray(251)
        reply[0] = (replySeq and 0xFF).toByte()
        reply[1] = ((replySeq ushr 8) and 0xFF).toByte()
        reply[2] = requestPayload.getOrElse(2) { 0 }
        reply[3] = MAVFTP_OPCODE_NAK.toByte()
        reply[4] = 1
        reply[5] = reqOpcode.toByte()
        reply[6] = 0; reply[7] = 0
        if (requestPayload.size >= 12) {
            requestPayload.copyInto(reply, destinationOffset = 8, startIndex = 8, endIndex = 12)
        }
        reply[12] = errorCode.toByte()
        sendMavftpReply(connection, frame, message, reply)
    }

    // ── PARAM_EXT handlers (camera definition parameters) ──────────────

    private fun handleParamExtRequestListLocked(
        connection: MavConnection,
        frame: MavFrame<out MavMessage<*>>,
        message: ParamExtRequestList,
    ): Boolean {
        // QGC sends this to the camera component (100) after downloading camdef.xml.
        if (!isForOwnedComponent(message.targetSystem, message.targetComponent)) {
            return false
        }
        for ((index, name) in CameraDefinition.PARAM_NAMES.withIndex()) {
            sendParamExtValueLocked(connection, name, index)
        }
        return true
    }

    private fun handleParamExtRequestReadLocked(
        connection: MavConnection,
        frame: MavFrame<out MavMessage<*>>,
        message: ParamExtRequestRead,
    ): Boolean {
        if (!isForOwnedComponent(message.targetSystem, message.targetComponent)) {
            return false
        }
        val index = message.paramIndex.toInt()
        val name = if (index >= 0 && index < CameraDefinition.PARAM_NAMES.size) {
            CameraDefinition.PARAM_NAMES[index]
        } else {
            message.paramId
        }
        val paramIndex = CameraDefinition.PARAM_INDEX_BY_NAME[name]
        if (paramIndex != null) {
            sendParamExtValueLocked(connection, name, paramIndex)
        }
        return true
    }

    private fun handleParamExtSetLocked(
        connection: MavConnection,
        frame: MavFrame<out MavMessage<*>>,
        message: ParamExtSet,
    ): Boolean {
        if (!isForOwnedComponent(message.targetSystem, message.targetComponent)) {
            return false
        }
        val name = message.paramId
        // QGC sends CUSTOM type (string) because the XML type is "string".
        val valueStr = message.paramValue.trimEnd('\u0000')
        var ackResult = ParamAck.ACCEPTED
        when (name) {
            "CAM_ISO" -> {
                val iso = valueStr.toIntOrNull()
                if (iso != null && iso in listOf(100, 200, 400, 800, 1600, 3200, 6400)) {
                    cameraIso = iso
                    dispatchWbExposure()
                } else {
                    ackResult = ParamAck.VALUE_UNSUPPORTED
                }
            }
            "CAM_SHUTTERSPD" -> {
                val shutterValue = canonicalizeShutterValue(valueStr)
                if (shutterValue != null && isShutterSupportedForMode(shutterValue, cameraMode)) {
                    cameraShutterSpdValue = shutterValue
                    dispatchWbExposure()
                } else {
                    ackResult = ParamAck.VALUE_UNSUPPORTED
                }
            }
            "CAM_PHOTORATIO" -> {
                val photoRatioValue = canonicalizePhotoRatioValue(valueStr)
                if (photoRatioValue != null) {
                    cameraPhotoRatioValue = photoRatioValue
                    dispatchPhotoResolution()
                } else {
                    ackResult = ParamAck.VALUE_UNSUPPORTED
                }
            }
            "CAM_VIDEORES" -> {
                val videoResValue = canonicalizeVideoResValue(valueStr)
                if (videoResValue != null) {
                    cameraVideoResValue = videoResValue
                    dispatchRecordResolution()
                } else {
                    ackResult = ParamAck.VALUE_UNSUPPORTED
                }
            }
            else -> {
                ackResult = ParamAck.VALUE_UNSUPPORTED
            }
        }
        // ACK from camera component
        sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, ParamExtAck {
            paramId = name
            paramValue = message.paramValue
            paramType = message.paramType
            paramResult = ackResult.wrap()
        })
        // Echo updated value
        val paramIndex = CameraDefinition.PARAM_INDEX_BY_NAME[name]
        if (paramIndex != null && ackResult == ParamAck.ACCEPTED) {
            sendParamExtValueLocked(connection, name, paramIndex)
        }
        return true
    }

    private fun markPendingCameraModeLocked(mode: CameraMode) {
        pendingCameraMode = mode
        pendingCameraModeExpiresAtMs = elapsedRealtimeMs() + CAMERA_MODE_PENDING_GRACE_MS
    }

    private fun markPendingVideoStateLocked(running: Boolean) {
        pendingVideoStateRunning = running
        pendingVideoStateExpiresAtMs = elapsedRealtimeMs() + CAMERA_RECORD_STATE_PENDING_GRACE_MS
    }

    private fun clearPendingVideoStateLocked() {
        pendingVideoStateRunning = null
        pendingVideoStateExpiresAtMs = 0L
    }

    private fun beginPendingVideoCommandLocked(
        command: MavCmd,
        targetSystem: UByte,
        targetComponent: UByte,
        desiredRunning: Boolean,
        connection: MavConnection?,
    ) {
        val nowElapsedMs = elapsedRealtimeMs()
        pendingVideoCommand = PendingVideoCommand(
            command = command,
            targetSystem = targetSystem,
            targetComponent = targetComponent,
            desiredRunning = desiredRunning,
            deadlineElapsedMs = nowElapsedMs + CAMERA_RECORD_ACK_TIMEOUT_MS,
            nextProgressAtMs = nowElapsedMs + CAMERA_RECORD_ACK_PROGRESS_MS,
        )
        markPendingVideoStateLocked(desiredRunning)
        if (connection != null) {
            sendCommandAckLocked(connection, targetSystem, targetComponent, command, MavResult.IN_PROGRESS, CAMERA_COMPONENT_ID)
        }
    }

    private fun completePendingVideoCommandLocked(connection: MavConnection?) {
        val pending = pendingVideoCommand ?: return
        pendingVideoCommand = null
        clearPendingVideoStateLocked()
        if (!pending.desiredRunning) {
            videoRestartBlockedUntilMs = maxOf(videoRestartBlockedUntilMs, elapsedRealtimeMs() + CAMERA_VIDEO_RESTART_COOLDOWN_MS)
        }
        if (connection != null) {
            sendCommandAckLocked(connection, pending.targetSystem, pending.targetComponent, pending.command, MavResult.ACCEPTED, CAMERA_COMPONENT_ID)
        }
    }

    private fun failPendingVideoCommandLocked(connection: MavConnection?) {
        val pending = pendingVideoCommand ?: return
        pendingVideoCommand = null
        clearPendingVideoStateLocked()
        if (connection != null) {
            sendCommandAckLocked(connection, pending.targetSystem, pending.targetComponent, pending.command, MavResult.FAILED, CAMERA_COMPONENT_ID)
        }
    }

    private fun processPendingVideoCommandLocked(connection: MavConnection?) {
        val pending = pendingVideoCommand ?: return
        val nowElapsedMs = elapsedRealtimeMs()
        if (nowElapsedMs >= pending.deadlineElapsedMs) {
            failPendingVideoCommandLocked(connection)
            return
        }
        if (connection != null && nowElapsedMs >= pending.nextProgressAtMs) {
            pending.nextProgressAtMs = nowElapsedMs + CAMERA_RECORD_ACK_PROGRESS_MS
            sendCommandAckLocked(connection, pending.targetSystem, pending.targetComponent, pending.command, MavResult.IN_PROGRESS, CAMERA_COMPONENT_ID)
        }
    }

    private fun publishLocalCameraModeLocked(connection: MavConnection?) {
        if (connection != null) {
            sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraSettings())
            val shutterParamIndex = CameraDefinition.PARAM_INDEX_BY_NAME["CAM_SHUTTERSPD"]
            if (shutterParamIndex != null) {
                sendParamExtValueLocked(connection, "CAM_SHUTTERSPD", shutterParamIndex)
            }
        }
    }

    private fun dispatchWbExposure() {
        val (ssUp, ssDown) = shutterValueToFraction(cameraShutterSpdValue) ?: Pair(1, 1000)
        val frame = WaypointProtocol.buildSetWbExposureFrame(
            iso = cameraIso,
            ssUp = ssUp,
            ssDown = ssDown,
            manualExp = true,
            autoWb = true,
        )
        sendPotensicFrame?.invoke(frame, "CAM_WB_EXPOSURE")
    }

    private fun dispatchPhotoResolution() {
        val resolutionCode = PHOTO_RATIO_TO_RESOLUTION_CODE[cameraPhotoRatioValue] ?: return
        val frame = WaypointProtocol.buildSetPhotoResolutionFrame(resolutionCode)
        sendPotensicFrame?.invoke(frame, "CAM_PHOTORATIO")
    }

    private fun dispatchRecordResolution() {
        val resolutionCode = VIDEO_RES_TO_CODE[cameraVideoResValue] ?: return
        val frame = WaypointProtocol.buildSetRecordResolutionFrame(resolutionCode)
        sendPotensicFrame?.invoke(frame, "CAM_VIDEORES")
    }

    /**
     * Potensic's CameraWB serializer derives ssUp/ssDown from the *display
     * string*, not from seconds/microseconds:
     * - "1/30"   -> (1, 30)
     * - "1/12.5" -> (100, 1250)
     * - "1.3"    -> (130, 100)
     */
    private fun shutterValueToFraction(rawValue: String): Pair<Int, Int>? {
        val value = canonicalizeShutterValue(rawValue) ?: return null
        if (!value.contains('/')) {
            return if (value.contains('.')) {
                Pair((value.toDouble() * 100.0 + 0.5).toInt(), 100)
            } else {
                Pair(value.toInt(), 1)
            }
        }
        val parts = value.split('/', limit = 2)
        val numerator = parts[0]
        val denominator = parts[1]
        return if (denominator.contains('.')) {
            Pair(100, (denominator.toDouble() * 100.0 + 0.5).toInt())
        } else {
            Pair(numerator.toInt(), denominator.toInt())
        }
    }

    /**
     * Accept current exact string values plus legacy microsecond strings from
     * earlier APK builds/cached camera definitions.
     */
    private fun canonicalizeShutterValue(rawValue: String): String? {
        var value = rawValue.trimEnd('\u0000').trim()
        if (value.endsWith("s", ignoreCase = true)) {
            value = value.dropLast(1)
        }
        if (value in SUPPORTED_SHUTTER_VALUES) {
            return value
        }
        val legacyUs = value.toIntOrNull()
        if (legacyUs != null) {
            return LEGACY_SHUTTER_US_TO_VALUE[legacyUs]
        }
        return null
    }

    private fun canonicalizePhotoRatioValue(rawValue: String): String? {
        val value = rawValue.trimEnd('\u0000').trim()
        return if (value in SUPPORTED_PHOTO_RATIO_VALUES) value else null
    }

    private fun canonicalizeVideoResValue(rawValue: String): String? {
        val value = rawValue.trimEnd('\u0000').trim()
        return if (value in SUPPORTED_VIDEO_RES_VALUES) value else null
    }

    private fun isShutterSupportedForMode(shutterValue: String, mode: CameraMode): Boolean {
        return if (mode == CameraMode.VIDEO) {
            shutterValue in SUPPORTED_RECORD_SHUTTER_VALUES
        } else {
            shutterValue in SUPPORTED_SHUTTER_VALUES
        }
    }

    private fun coerceShutterValueForMode(shutterValue: String, mode: CameraMode): String {
        val canonical = canonicalizeShutterValue(shutterValue) ?: return "1/1000"
        if (isShutterSupportedForMode(canonical, mode)) {
            return canonical
        }
        val candidates = if (mode == CameraMode.VIDEO) SUPPORTED_RECORD_SHUTTER_VALUES else SUPPORTED_SHUTTER_VALUES
        val currentValue = shutterDownValue(canonical)
        return candidates.minByOrNull { kotlin.math.abs(shutterDownValue(it) - currentValue) } ?: "1/1000"
    }

    private fun shutterDownValue(value: String): Double {
        val parts = value.split('/', limit = 2)
        return if (parts.size == 1) {
            1.0 / parts[0].toDouble()
        } else {
            parts[1].toDouble()
        }
    }

    private fun potensicModeForCameraMode(mode: CameraMode): Pair<Int, Int> = when (mode) {
        CameraMode.VIDEO -> Pair(WaypointProtocol.CAML_MODE_RECORD, WaypointProtocol.CAML_SUB_SINGLE)
        CameraMode.IMAGE, CameraMode.IMAGE_SURVEY -> Pair(WaypointProtocol.CAML_MODE_PHOTO, WaypointProtocol.CAML_SUB_SINGLE)
    }

    private fun buildPotensicCameraModeFrame(mode: CameraMode): ByteArray {
        val potensicMode = potensicModeForCameraMode(mode)
        return WaypointProtocol.buildCameraProFrame(
            mode = potensicMode.first,
            subMode = potensicMode.second,
            intervalMs = 0,
        )
    }

    private fun cameraModeFromTelemetry(status: CameraModeStatusLite): CameraMode = when (status.workModeCode) {
        WaypointProtocol.CAML_MODE_RECORD -> CameraMode.VIDEO
        else -> CameraMode.IMAGE
    }

    private fun captureStatusesFromTelemetry(status: CameraModeStatusLite): Pair<Int, Int> {
        val imageStatus = when {
            status.isPhotoIntervalMode() && status.active -> PHOTO_CAPTURE_INTERVAL_IN_PROGRESS
            status.isPhotoIntervalMode() -> PHOTO_CAPTURE_INTERVAL_IDLE
            status.isPhotoCaptureActive() -> PHOTO_CAPTURE_IN_PROGRESS
            else -> PHOTO_CAPTURE_IDLE
        }
        val videoStatus = if (status.isVideoCaptureRunning()) {
            VIDEO_CAPTURE_STATUS_RUNNING
        } else {
            VIDEO_CAPTURE_STATUS_STOPPED
        }
        return Pair(imageStatus, videoStatus)
    }

    private fun storageStatusForSdState(sdStateCode: Int): StorageStatus = when (sdStateCode) {
        1 -> StorageStatus.READY
        4 -> StorageStatus.UNFORMATTED
        0, 2, 10, 255 -> StorageStatus.EMPTY
        else -> StorageStatus.NOT_SUPPORTED
    }

    /** True only when the drone reports the SD card as READY for capture. */
    private fun isStorageReadyForCapture(): Boolean =
        storageStatusForSdState(cameraSdCardStateCode) == StorageStatus.READY

    private fun setLocalVideoCaptureStatusLocked(running: Boolean, connection: MavConnection?) {
        val previousMode = cameraMode
        val previousVideoStatus = cameraVideoStatus
        if (running) {
            cameraMode = CameraMode.VIDEO
            cameraVideoStatus = VIDEO_CAPTURE_STATUS_RUNNING
            if (cameraRecordingStartElapsedMs == null) {
                cameraRecordingStartElapsedMs = elapsedRealtimeMs()
            }
        } else {
            cameraVideoStatus = VIDEO_CAPTURE_STATUS_STOPPED
            cameraRecordingStartElapsedMs = null
        }
        if (connection != null) {
            if (cameraMode != previousMode) {
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraSettings())
            }
            if (cameraVideoStatus != previousVideoStatus) {
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
            }
        }
    }

    private fun syncCameraRecordStateLocked(isStart: Boolean?, connection: MavConnection?) {
        if (isStart == null) {
            return
        }
        val pending = pendingVideoCommand
        if (pending != null) {
            if (isStart == pending.desiredRunning) {
                completePendingVideoCommandLocked(connection)
            } else {
                failPendingVideoCommandLocked(connection)
            }
        }
        clearPendingVideoStateLocked()
        setLocalVideoCaptureStatusLocked(running = isStart, connection = connection)
    }

    private fun syncCameraTelemetryLocked(status: CameraModeStatusLite?, connection: MavConnection?) {
        if (status == null) {
            return
        }
        val telemetryMode = cameraModeFromTelemetry(status)
        val previousShutter = cameraShutterSpdValue
        val previousImageStatus = cameraImageStatus
        val previousVideoStatus = cameraVideoStatus
        val previousSdState = cameraSdCardStateCode

        var modeChanged = false
        val pendingMode = pendingCameraMode
        val nowElapsedMs = elapsedRealtimeMs()
        val allowTelemetryModeUpdate = when {
            pendingMode == null -> true
            telemetryMode == pendingMode -> {
                // Drone confirms our requested mode — clear pending.
                pendingCameraMode = null
                pendingCameraModeExpiresAtMs = 0L
                true
            }
            nowElapsedMs >= pendingCameraModeExpiresAtMs -> {
                // Pending mode grace period expired without drone confirmation.
                // Stop pinning MAVLink state and let telemetry re-sync so QGC
                // does not stay stuck on a mode the drone never adopted.
                pendingCameraMode = null
                pendingCameraModeExpiresAtMs = 0L
                true
            }
            else -> {
                // Ignore contradictory telemetry.  The user explicitly chose a mode
                // via QGC; do not let heartbeat flap it back.  The pending mode stays
                // until the drone confirms it, the grace period expires, or the next
                // user-triggered mode change overwrites it.
                false
            }
        }

        if (allowTelemetryModeUpdate && telemetryMode != cameraMode) {
            cameraMode = telemetryMode
            modeChanged = true
        }
        cameraShutterSpdValue = coerceShutterValueForMode(cameraShutterSpdValue, cameraMode)
        val shutterChanged = cameraShutterSpdValue != previousShutter

        val (telemetryImageStatus, telemetryVideoStatus) = captureStatusesFromTelemetry(status)
        var imageStatus = telemetryImageStatus
        var videoStatus = telemetryVideoStatus
        val pendingVideoState = pendingVideoStateRunning
        val telemetryRunning = telemetryVideoStatus == VIDEO_CAPTURE_STATUS_RUNNING
        val allowTelemetryVideoUpdate = when {
            pendingVideoState == null -> true
            telemetryRunning == pendingVideoState -> {
                clearPendingVideoStateLocked()
                true
            }
            nowElapsedMs < pendingVideoStateExpiresAtMs -> false
            else -> {
                clearPendingVideoStateLocked()
                true
            }
        }
        if (!allowTelemetryVideoUpdate) {
            imageStatus = previousImageStatus
            videoStatus = previousVideoStatus
        }

        cameraImageStatus = imageStatus
        cameraVideoStatus = videoStatus
        cameraSdCardStateCode = status.sdCardStateCode

        if (previousVideoStatus != VIDEO_CAPTURE_STATUS_RUNNING && videoStatus == VIDEO_CAPTURE_STATUS_RUNNING) {
            cameraRecordingStartElapsedMs = elapsedRealtimeMs()
        } else if (previousVideoStatus == VIDEO_CAPTURE_STATUS_RUNNING && videoStatus != VIDEO_CAPTURE_STATUS_RUNNING) {
            cameraRecordingStartElapsedMs = null
        }

        val pending = pendingVideoCommand
        if (allowTelemetryVideoUpdate && pending != null && telemetryRunning == pending.desiredRunning) {
            completePendingVideoCommandLocked(connection)
        }

        val captureStatusChanged = previousImageStatus != imageStatus || previousVideoStatus != videoStatus
        val storageStatusChanged = previousSdState != cameraSdCardStateCode

        if (!modeChanged && !shutterChanged && !captureStatusChanged && !storageStatusChanged) {
            return
        }
        if (connection != null) {
            if (modeChanged || shutterChanged) {
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraSettings())
                if (shutterChanged) {
                    val shutterParamIndex = CameraDefinition.PARAM_INDEX_BY_NAME["CAM_SHUTTERSPD"]
                    if (shutterParamIndex != null) {
                        sendParamExtValueLocked(connection, "CAM_SHUTTERSPD", shutterParamIndex)
                    }
                }
            }
            if (captureStatusChanged) {
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildCameraCaptureStatus())
            }
            if (storageStatusChanged) {
                sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, buildStorageInformation())
            }
        }
    }

    private fun elapsedRealtimeMs(): Long {
        return try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.currentTimeMillis()
        }
    }

    private fun sendParamExtValueLocked(connection: MavConnection, name: String, index: Int) {
        // Use CUSTOM type with decimal string values — safe UTF-8 round-trip
        // through mavlink-kotlin's String-based char[128] mapping.
        val valueStr = when (name) {
            "CAM_ISO" -> cameraIso.toString()
            "CAM_SHUTTERSPD" -> cameraShutterSpdValue
            "CAM_PHOTORATIO" -> cameraPhotoRatioValue
            "CAM_VIDEORES" -> cameraVideoResValue
            else -> ""
        }
        sendUnsignedV2Locked(connection, SYSTEM_ID, CAMERA_COMPONENT_ID, ParamExtValue {
            paramId = name
            paramValue = valueStr
            paramType = MavParamExtType.CUSTOM.wrap()
            paramCount = CameraDefinition.PARAM_NAMES.size.toUShort()
            paramIndex = index.toUShort()
        })
    }

    private fun sendParamValueLocked(connection: MavConnection, param: CompatibilityParam, valueOverride: Float? = null) {
        sendUnsignedV2Locked(connection, ParamValue {
            paramId = param.name
            paramValue = valueOverride ?: compatibilityParameters.effectiveValue(param, latestSnapshot)
            paramType = param.type.wrap()
            paramCount = compatibilityParameters.all().size.toUShort()
            paramIndex = param.index.toUShort()
        })
    }

    private fun sendCommandAckLocked(
        connection: MavConnection,
        targetSystem: UByte,
        targetComponent: UByte,
        command: MavCmd,
        result: MavResult,
        sourceComponentId: UByte = COMPONENT_ID,
    ) {
        currentDispatchTrace?.commandAcks?.add(
            CommandAckRecord(
                cmd = command.value.toInt(),
                cmdName = command.name,
                result = result.name,
                srcComponent = sourceComponentId.toInt(),
            )
        )
        sendUnsignedV2Locked(connection, SYSTEM_ID, sourceComponentId, CommandAck {
            this.command = command.wrap()
            this.result = result.wrap()
            progress = 0.toUByte()
            resultParam2 = 0
            this.targetSystem = targetSystem
            this.targetComponent = targetComponent
        })
    }

    /**
     * Build a [DispatchTrace] scratch record for the given inbound frame.
     * Only [CommandLong] / [CommandInt] populate the `cmd` / `cmd_name`
     * fields; other message types leave them null and rely on `type`.
     */
    private fun buildDispatchTraceLocked(frame: MavFrame<out MavMessage<*>>): DispatchTrace {
        val message = frame.message
        val (cmd, cmdName) = when (message) {
            is CommandLong -> Pair(message.command.value.toInt(), (message.command.entry?.name))
            is CommandInt -> Pair(message.command.value.toInt(), (message.command.entry?.name))
            else -> Pair(null, null)
        }
        val (targetSys, targetComp) = extractTargetPairLocked(message)
        val msgId: Long? = try {
            val companion = message.instanceCompanion
            val method = companion.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && it.name.startsWith("getId")
            }
            when (val value = method?.invoke(companion)) {
                is Int -> value.toUInt().toLong()
                is Long -> value.toULong().toLong()
                else -> value?.toString()?.toLongOrNull()
            }
        } catch (_: Exception) {
            null
        }
        return DispatchTrace(
            tsSeconds = System.currentTimeMillis() / 1000.0,
            messageType = message.javaClass.simpleName,
            msgId = msgId,
            cmd = cmd,
            cmdName = cmdName,
            targetSystem = targetSys,
            targetComponent = targetComp,
            srcSystem = frame.systemId.toInt(),
            srcComponent = frame.componentId.toInt(),
            sequence = frame.sequence.toInt(),
        )
    }

    private fun extractTargetPairLocked(message: MavMessage<*>): Pair<Int?, Int?> {
        val sys = try {
            val m = message.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && it.name.startsWith("getTargetSystem")
            }
            (m?.invoke(message) as? Byte)?.toUByte()?.toInt()
        } catch (_: Exception) {
            null
        }
        val comp = try {
            val m = message.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && it.name.startsWith("getTargetComponent")
            }
            (m?.invoke(message) as? Byte)?.toUByte()?.toInt()
        } catch (_: Exception) {
            null
        }
        return Pair(sys, comp)
    }

    private fun isForLocalTarget(targetSystem: UByte, targetComponent: UByte? = null): Boolean {
        if (targetSystem != 0.toUByte() && targetSystem != SYSTEM_ID) {
            return false
        }
        if (targetComponent != null && targetComponent != 0.toUByte() && targetComponent != COMPONENT_ID) {
            return false
        }
        return true
    }

    /**
     * Like [isForLocalTarget] but also accepts commands addressed to the camera
     * (100), gimbal (187), and Remote ID/ODID (236) components this server emits
     * heartbeats for. QGC sends component-scoped commands directly to discovered
     * component IDs, so the autopilot-only check would silently drop them.
     */
    private fun isForOwnedComponent(targetSystem: UByte, targetComponent: UByte): Boolean {
        if (targetSystem != 0.toUByte() && targetSystem != SYSTEM_ID) {
            return false
        }
        return targetComponent == 0.toUByte() ||
            targetComponent == COMPONENT_ID ||
            targetComponent == CAMERA_COMPONENT_ID ||
            targetComponent == GIMBAL_COMPONENT_ID ||
            targetComponent == ODID_COMPONENT_ID
    }

    private fun zeroBytes(count: Int): List<UByte> = List(count) { 0u }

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
                    // Request mission items using the MAVLink 2 INT variant only.
                    // QGC answers both MISSION_REQUEST_INT and legacy MISSION_REQUEST,
                    // so sending both causes duplicate MISSION_ITEM_INT uploads.
                    sendUnsignedV2Locked(connection, MissionRequestInt {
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
                    currentDispatchTrace?.missionAcks?.add(
                        MissionAckRecord(
                            result = result.name,
                            missionType = missionType.name,
                            srcComponent = COMPONENT_ID.toInt(),
                        )
                    )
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

            override fun sendCommandAck(
                targetSystem: UByte,
                targetComponent: UByte,
                command: MavCmd,
                result: MavResult,
                sourceComponent: UByte,
            ) {
                synchronized(lock) {
                    if (activeConnection !== connection) return
                    val source = if (sourceComponent == 0.toUByte()) COMPONENT_ID else sourceComponent
                    sendCommandAckLocked(connection, targetSystem, targetComponent, command, result, source)
                }
            }

            override fun sendStatusText(severity: MavSeverity, text: String) {
                synchronized(lock) {
                    if (activeConnection !== connection) return
                    sendUnsignedV2Locked(connection, Statustext {
                        this.severity = severity.wrap()
                        this.text = text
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
