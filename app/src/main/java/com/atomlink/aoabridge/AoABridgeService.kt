package com.atomlink.aoabridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.divpundir.mavlink.definitions.common.MavSeverity
import com.atomlink.aoabridge.UsbAccessorySession.UsbSessionListener
import com.atomlink.aoabridge.mavlink.CompatibilityParameterStore
import com.atomlink.aoabridge.mavlink.MavlinkJsonlLogger
import com.atomlink.aoabridge.mavlink.MavlinkUdpServer
import com.atomlink.aoabridge.mission.MissionDebugJsonlLogger
import com.atomlink.aoabridge.mission.MissionFrameSender
import com.atomlink.aoabridge.mission.MissionProtocolHandler
import com.atomlink.aoabridge.mission.MissionTelemetryLatch
import com.atomlink.aoabridge.mission.WaypointProtocol
import com.atomlink.aoabridge.mission.WaypointUploader
import com.atomlink.aoabridge.remoteid.RemoteIdManager
import com.atomlink.aoabridge.AoARawFrameJsonlLogger
import com.atomlink.aoabridge.telemetry.TelemetryObserver
import com.atomlink.aoabridge.telemetry.TelemetrySnapshotLite
import com.atomlink.aoabridge.video.DecoderState
import com.atomlink.aoabridge.video.PhoneVideoController
import com.atomlink.aoabridge.video.UsbTxQueue
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

class AoABridgeService : Service(), UsbSessionListener {

    companion object {
        const val CHANNEL_ID = "aoa_bridge_channel"
        const val NOTIFICATION_ID = 1
        const val EXTRA_PERMISSION_GRANTED = "permission_granted"
        const val ACTION_REDISCOVER_ACCESSORY = "com.atomlink.aoabridge.REDISCOVER_ACCESSORY"
        const val ACTION_STOP = "com.atomlink.aoabridge.STOP"
        const val ACTION_STATUS_UPDATE = "com.atomlink.aoabridge.STATUS_UPDATE"
        const val ACTION_REMOTE_ID_READ = "com.atomlink.aoabridge.REMOTE_ID_READ"
        const val ACTION_VIDEO_DUMP_TOGGLE = "com.atomlink.aoabridge.VIDEO_DUMP_TOGGLE"
        const val EXTRA_VIDEO_DUMP_ENABLED = "video_dump_enabled"
        const val ACTION_VIDEO_BITRATE_SET = "com.atomlink.aoabridge.VIDEO_BITRATE_SET"
        const val EXTRA_VIDEO_BITRATE_KBPS = "video_bitrate_kbps"
        const val EXTRA_STATUS_TEXT = "status_text"
        const val EXTRA_STATUS_STATE = "status_state"
        const val EXTRA_CLIENT_COUNT = "client_count"
        const val EXTRA_ACCESSORY_NAME = "accessory_name"
        const val EXTRA_RTSP_URI = "rtsp_uri"
        const val ACTION_TELEMETRY_UPDATE = "com.atomlink.aoabridge.TELEMETRY_UPDATE"
        const val EXTRA_TELEMETRY_TEXT = "telemetry_text"
        const val ACTION_HUD_UPDATE = "com.atomlink.aoabridge.HUD_UPDATE"
        const val EXTRA_HUD_BATTERY_PCT = "hud_battery_pct"
        const val EXTRA_HUD_VOLTAGE = "hud_voltage"
        const val EXTRA_HUD_GPS_SATS = "hud_gps_sats"
        const val EXTRA_HUD_ALTITUDE = "hud_altitude"
        const val EXTRA_HUD_DISTANCE = "hud_distance"
        const val EXTRA_HUD_HEADING = "hud_heading"
        const val EXTRA_HUD_FLIGHT_MODE = "hud_flight_mode"
        const val EXTRA_HUD_DECODER_STATE = "hud_decoder_state"
        const val EXTRA_HUD_SOURCE_CODEC = "hud_source_codec"
        const val EXTRA_HUD_RESOLUTION = "hud_resolution"
        @Volatile var latestStatus = "Connect your RC via USB-C, then tap Start"
        @Volatile var latestRtspUri: String? = null
        @Volatile var latestState = "idle"
        @Volatile var latestClientCount = 0
        @Volatile var latestAccessoryName: String? = null
        @Volatile var latestTelemetryText = "Waiting for local telemetry..."
        @Volatile var isRunning = false

        // Preview surface: set by MainActivity via SurfaceHolder callback.
        // Held statically so the surface survives service create/destroy races.
        @Volatile private var pendingPreviewSurface: android.view.Surface? = null
        @Volatile private var runningInstance: AoABridgeService? = null

        /**
         * Called from MainActivity when the preview SurfaceView is
         * created/changed/destroyed. If a video controller is live, the
         * surface is routed to it immediately; otherwise it is stashed and
         * picked up when the pipeline starts.
         */
        fun setPreviewSurface(surface: android.view.Surface?) {
            pendingPreviewSurface = surface
            runningInstance?.videoController?.setPreviewSurface(surface)
        }

        data class VideoHudSnapshot(
            val previewActive: Boolean,
            val decoderState: String?,
            val codec: String?,
            val resolution: String?,
        )

        fun currentVideoHudSnapshot(): VideoHudSnapshot {
            val stats = runningInstance?.videoController?.fullStats()
            val decStats = stats?.decoderStats
            val decoderState = when (decStats?.state) {
                DecoderState.READY -> "OK"
                DecoderState.WAITING_FOR_PARAMS -> "WAIT"
                DecoderState.FAILED -> "ERR"
                else -> null
            }
            val codec = decStats?.sourceCodec?.name
            val resolution = if (decStats != null && decStats.width > 0 && decStats.height > 0) {
                "${decStats.width}x${decStats.height}"
            } else {
                null
            }
            val previewActive = stats?.previewAttached == true && (
                stats.glFramesRendered > 0 ||
                    decStats?.state == DecoderState.READY ||
                    codec != null ||
                    resolution != null
                )
            return VideoHudSnapshot(
                previewActive = previewActive,
                decoderState = decoderState,
                codec = codec,
                resolution = resolution,
            )
        }

        private const val TAG = "AoABridgeService"
        private const val SAFETY_FLIGHT_SETTINGS_MIN_RETRY_MS = 2_000L
        private const val FLIGHT_SETTINGS_SAFE_MAX_AGE_MS = 30_000L
        private const val FLIGHT_HEARTBEAT_INTERVAL_MS = 100L
        private const val STARTUP_TELEMETRY_RETRY_DELAY_MS = 1_500L
        private const val STARTUP_TELEMETRY_REOPEN_DELAY_MS = 2_500L
        private const val MAX_STARTUP_USB_RECOVERY_ATTEMPTS = 1
        val INIT_FRAME = byteArrayOf(
            0xFE.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x12.toByte(),
            0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
            0x00.toByte()
        )
    }

    private var notification: Notification? = null
    private var usbSession: UsbAccessorySession? = null
    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private var tcpServer: com.atomlink.aoabridge.TcpBridgeServer? = null
    private var readerThread: Thread? = null
    private var writerThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val bridgeLock = Any()
    @Volatile private var readerRunning = false
    @Volatile private var writerRunning = false
    @Volatile private var heartbeatRunning = false
    @Volatile private var sessionGeneration = 0

    private var usbTxQueue: UsbTxQueue? = null
    private var videoController: PhoneVideoController? = null
    private var telemetryObserver: TelemetryObserver? = null
    private var mavlinkServer: MavlinkUdpServer? = null
    private var mavlinkJsonlLogger: MavlinkJsonlLogger? = null
    private var missionDebugLogger: MissionDebugJsonlLogger? = null
    private var aoaRawLogger: AoARawFrameJsonlLogger? = null
    private var missionTelemetryLatch: MissionTelemetryLatch? = null
    private var missionProtocolHandler: MissionProtocolHandler? = null
    private var remoteIdManager: RemoteIdManager? = null
    private var waypointUploader: WaypointUploader? = null
    private var compatibilityParameters: CompatibilityParameterStore? = null
    @Volatile private var latestTelemetrySnapshot: TelemetrySnapshotLite? = null
    @Volatile private var latestMavlinkText = "MAVLink UDP: not started"
    @Volatile private var lastSafetyFlightSettingsTxMs = 0L
    @Volatile private var lastHudBroadcastMs = 0L
    @Volatile private var startupUsbRecoveryAttempts = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val initialStatus = "Initializing USB..."
        publishStatus("starting", initialStatus)
        notification = buildNotification(initialStatus)
        startForeground(NOTIFICATION_ID, notification!!)

        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:AoABridge")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "$packageName:AoABridge")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        usbSession = UsbAccessorySession(this, this)
        usbSession?.discoverAndRequestPermission()
        isRunning = true
        runningInstance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REDISCOVER_ACCESSORY,
            android.hardware.usb.UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> {
                updateNotification("connecting", "Discovering accessory...")
                usbSession?.discoverAndRequestPermission()
                return START_STICKY
            }
            ACTION_REMOTE_ID_READ -> {
                remoteIdManager?.requestRead()
                return START_STICKY
            }
            ACTION_VIDEO_DUMP_TOGGLE -> {
                val enabled = intent.getBooleanExtra(EXTRA_VIDEO_DUMP_ENABLED, false)
                videoController?.setRawDumpEnabled(enabled, filesDir)
                return START_STICKY
            }
            ACTION_VIDEO_BITRATE_SET -> {
                val kbps = intent.getIntExtra(EXTRA_VIDEO_BITRATE_KBPS, 0)
                if (kbps in 1000..20480) {
                    videoController?.setLiveViewBitrate(kbps)
                } else {
                    Log.w(TAG, "Ignoring VIDEO_BITRATE_SET: kbps=$kbps out of range 1000..20480")
                }
                return START_STICKY
            }
        }
        val permissionGranted = intent?.getBooleanExtra(EXTRA_PERMISSION_GRANTED, false)
        if (permissionGranted == true) {
            updateNotification("connecting", "Opening accessory...")
            usbSession?.openAccessory()
        } else {
            updateNotification("starting", "Initializing USB...")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stopBridge("Stopped")
        usbSession?.close(notify = false)
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
        wifiLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wifiLock = null
        publishStatus("stopped", "Stopped")
        isRunning = false
        if (runningInstance === this) runningInstance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onAccessoryOpened(inputStream: InputStream, outputStream: OutputStream) {
        val server: TcpBridgeServer
        val generation: Int
        synchronized(bridgeLock) {
            stopBridgeLocked(null)
            this.inputStream = inputStream
            this.outputStream = outputStream
            usbTxQueue = UsbTxQueue()
            latestTelemetrySnapshot = null
            latestMavlinkText = "MAVLink UDP: listening on :14550, waiting for QGC"
            lastSafetyFlightSettingsTxMs = 0L
            missionTelemetryLatch = MissionTelemetryLatch()
            missionDebugLogger = try {
                MissionDebugJsonlLogger(filesDir).also {
                    Log.i(TAG, "Mission JSONL logging enabled: ${it.path}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start mission JSONL logger", e)
                null
            }
            aoaRawLogger = try {
                AoARawFrameJsonlLogger(filesDir).also {
                    Log.i(TAG, "AoA raw frame logging enabled: ${it.path}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start AoA raw frame logger", e)
                null
            }
            waypointUploader = WaypointUploader(
                frameSender = MissionFrameSender { frame ->
                    missionDebugLogger?.logTx(frame)
                    usbTxQueue?.offer(frame, "mission") == true
                },
                telemetryLatch = missionTelemetryLatch,
                debugLogger = missionDebugLogger,
            )
            val sharedCompatibilityParameters = CompatibilityParameterStore(1u)
            compatibilityParameters = sharedCompatibilityParameters
            missionProtocolHandler = MissionProtocolHandler(
                uploaderProvider = { waypointUploader },
                onStatus = { text -> Log.i(TAG, text) },
                onCustomModeOverride = { customMode, durationMs ->
                    mavlinkServer?.setCustomModeOverride(customMode, durationMs)
                },
                onArmedOverride = { armed, durationMs ->
                    mavlinkServer?.setArmedOverride(armed, durationMs)
                },
                onFlightSettingsSafetyNudge = { reason ->
                    enqueueSafetyFlightSettings(reason)
                },
                defaultCruiseSpeedMsProvider = {
                    val wpnavSpeedCmS = sharedCompatibilityParameters.currentValue("WPNAV_SPEED") ?: 0f
                    if (wpnavSpeedCmS > 0f) wpnavSpeedCmS / 100.0 else 0.0
                },
                onMissionPaused = {
                    mavlinkServer?.resetMissionProgress()
                },
                armedStateProvider = {
                    mavlinkServer?.currentArmedState()
                },
                debugLogger = missionDebugLogger,
                sendStatusText = { severity, text ->
                    mavlinkServer?.broadcastStatusText(severity, text)
                },
            )
            remoteIdManager = RemoteIdManager(
                sendFrame = { frame -> usbTxQueue?.offer(frame, "remote_id") == true },
                debugLogger = missionDebugLogger,
                onStatus = { text -> Log.i(TAG, text) },
            )
            remoteIdManager?.requestRead()
            mavlinkJsonlLogger = try {
                MavlinkJsonlLogger(filesDir).also {
                    Log.i(TAG, "MAVLink JSONL logging enabled: ${it.path}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start MAVLink JSONL logger", e)
                null
            }
            mavlinkServer = MavlinkUdpServer(
                onStatus = { text ->
                    updateMavlinkStatus(text)
                },
                onFrame = { frame, responder ->
                    missionProtocolHandler?.onFrame(frame, responder)
                    remoteIdManager?.onFrame(frame)
                },
                logger = mavlinkJsonlLogger,
                compatibilityParameters = sharedCompatibilityParameters,
                sendPotensicFrame = { frame, source ->
                    missionDebugLogger?.logTx(frame, source)
                    usbTxQueue?.offer(frame, source) == true
                },
                videoStreamUriProvider = {
                    latestRtspUri?.takeIf { it.isNotBlank() }
                        ?: videoController?.getRtspUri()?.takeIf { it.isNotBlank() }
                },
                onMissionComplete = {
                    missionProtocolHandler?.onMissionComplete()
                },
            ).also { it.start() }
            telemetryObserver = TelemetryObserver(onSnapshot = { snapshot ->
                missionTelemetryLatch?.onSnapshot(snapshot)
                missionDebugLogger?.onSnapshot(snapshot)
                remoteIdManager?.onRemoteIdConfig(snapshot.remoteIdConfig)
                mavlinkServer?.onSnapshot(snapshot)
                publishTelemetry(snapshot)
            })
            videoController = PhoneVideoController(
                context = this,
                txQueue = usbTxQueue!!,
                onStatus = { state, text, rtspUri ->
                    updateNotification(state, text, rtspUri)
                }
            ).also { it.setPreviewSurface(pendingPreviewSurface) }
            server = TcpBridgeServer(this, 8555, AoAFraming(), usbSession!!)
            tcpServer = server
            readerRunning = true
            writerRunning = true
            heartbeatRunning = true
            sessionGeneration += 1
            generation = sessionGeneration
        }
        latestAccessoryName = usbSession?.accessoryName
        updateNotification("connecting", "Sending INIT...")
        server.onClientCountChanged = { count ->
            latestClientCount = count
            updateNotification("running", bridgeStatusText(count))
        }
        server.start()

        // Start video pipeline. On reopened USB sessions, send a 2-shot
        // reconnect burst as the Atom-2 approximation of the stock app's
        // link-switch behavior. This is intentionally broader than a semantic
        // in-app link/path switch detector.
        val isReconnect = generation > 1
        Log.i(TAG, "Starting video pipeline: generation=$generation sessionGeneration=$sessionGeneration isReconnect=$isReconnect")
        videoController?.start(isReconnect = isReconnect)

        // Send INIT frame through shared queue (not direct write) to avoid races.
        usbTxQueue?.offer(INIT_FRAME, "init")
        updateNotification("running", bridgeStatusText(0))
        Log.i(TAG, "INIT enqueued, bridge active")

        readerThread = Thread { usbReaderLoop(generation) }
        readerThread?.start()

        writerThread = Thread { usbWriterLoop(generation) }
        writerThread?.start()

        heartbeatThread = Thread { heartbeatLoop(generation) }
        heartbeatThread?.start()

        scheduleStartupFlightSettingsSync(generation)
        scheduleStartupTelemetryRecovery(generation)
    }

    override fun onAccessoryClosed(reason: String) {
        stopBridge(reason)
        updateNotification("error", "USB disconnected: $reason")
    }

    override fun onPermissionDenied() {
        updateNotification("error", "USB permission denied")
    }

    private fun usbReaderLoop(generation: Int) {
        val buf = ByteArray(65536)
        val videoCtrl = videoController
        val accum = ByteArrayOutputStream()
        tcpServer?.let { server ->
            while (readerRunning && generation == sessionGeneration) {
                try {
                    val n = inputStream?.read(buf) ?: break
                    if (n <= 0) {
                        handleTransportFailure(generation, "USB stream closed")
                        break
                    }
                    accum.write(buf, 0, n)
                    val data = accum.toByteArray()
                    val result = server.framing.parseBuffer(data)
                    if (result.consumedBytes > 0) {
                        if (result.consumedBytes >= data.size) {
                            accum.reset()
                        } else {
                            val remaining = data.copyOfRange(result.consumedBytes, data.size)
                            accum.reset()
                            accum.write(remaining)
                        }
                    }
                    for (frame in result.frames) {
                        if (frame.type == 0x06) {
                            // Video payload — phone owns it, do NOT forward to companion.
                            videoCtrl?.onAoAVideoPayload(frame.payload)
                        } else {
                            aoaRawLogger?.logRx(frame.type, frame.payload)
                            telemetryObserver?.onAoAFrame(frame.type, frame.payload)
                            if (isMediaChannelAckFrame(frame.payload)) {
                                remoteIdManager?.requestReadIfStale("media_rx_ready")
                            }
                            // Control/telemetry — forward to companion as before.
                            server.broadcastAoAFrame(frame.rawFrame)
                        }
                    }
                } catch (e: Exception) {
                    handleTransportFailure(generation, "USB read failed", e)
                    break
                }
            }
        }
    }

    private fun usbWriterLoop(generation: Int) {
        val txQueue = usbTxQueue
        tcpServer?.let { server ->
            while (writerRunning && generation == sessionGeneration) {
                try {
                    // 1. Drain companion-originated frames into shared queue.
                    val companionFrames = server.getPendingFrames()
                    for (frame in companionFrames) {
                        txQueue?.offer(frame, "companion")
                    }
                    enqueuePendingFlightSettings()
                    // 2. Drain shared queue (companion + local + heartbeat).
                    val items = txQueue?.drain() ?: continue
                    for (item in items) {
                        val wrapped = server.framing.wrapAoA(item.inner)
                        aoaRawLogger?.logTx(wrapped)
                        outputStream?.write(wrapped)
                        outputStream?.flush()
                    }
                    Thread.sleep(20)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (e: Exception) {
                    handleTransportFailure(generation, "USB write failed", e)
                    break
                }
            }
        }
    }

    private fun heartbeatLoop(generation: Int) {
        while (heartbeatRunning && generation == sessionGeneration) {
            try {
                // Stock app and Python send cmd=0x0300 every ~100 ms while connected.
                // This is a flight-controller heartbeat, not the MAVLink heartbeat;
                // without it the FC can stall during waypoint execution.
                val frame = WaypointProtocol.buildFlightHeartbeatFrame()
                if (usbTxQueue?.offer(frame, "flight_heartbeat") == true) {
                    missionDebugLogger?.logTx(frame, "flight_heartbeat")
                }
                Thread.sleep(FLIGHT_HEARTBEAT_INTERVAL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (e: Exception) {
                handleTransportFailure(generation, "Flight heartbeat failed", e)
                break
            }
        }
    }

    private fun handleTransportFailure(generation: Int, reason: String, error: Exception? = null) {
        synchronized(bridgeLock) {
            if (generation != sessionGeneration) {
                return
            }
        }
        if (error != null) {
            Log.w(TAG, reason, error)
        } else {
            Log.w(TAG, reason)
        }
        usbSession?.close(reason)
    }

    private fun stopBridge(reason: String?) {
        synchronized(bridgeLock) {
            sessionGeneration += 1
            stopBridgeLocked(reason)
        }
    }

    private fun stopBridgeLocked(reason: String?) {
        readerRunning = false
        writerRunning = false
        heartbeatRunning = false
        // Stop video pipeline before closing streams.
        videoController?.stop()
        videoController = null
        telemetryObserver?.reset()
        telemetryObserver = null
        mavlinkServer?.stop()
        mavlinkServer = null
        try { mavlinkJsonlLogger?.close() } catch (_: Exception) {}
        mavlinkJsonlLogger = null
        try { missionDebugLogger?.close() } catch (_: Exception) {}
        missionDebugLogger = null
        try { aoaRawLogger?.close() } catch (_: Exception) {}
        aoaRawLogger = null
        missionTelemetryLatch?.reset()
        missionTelemetryLatch = null
        missionProtocolHandler = null
        remoteIdManager = null
        waypointUploader = null
        compatibilityParameters = null
        usbTxQueue = null
        try { inputStream?.close() } catch (_: Exception) {}
        try { outputStream?.close() } catch (_: Exception) {}
        inputStream = null
        outputStream = null
        readerThread = null
        writerThread = null
        heartbeatThread = null
        tcpServer?.stop()
        tcpServer = null
        latestTelemetrySnapshot = null
        latestMavlinkText = "MAVLink UDP: stopped"
        latestRtspUri = null
        publishTelemetryText(composeTelemetryText(null))
        if (reason != null) {
            Log.i(TAG, reason)
        }
    }

    /**
     * Lift the drone's beginner-mode / safety altitude cap at startup.
     *
     * Beginner mode (and a low persisted limit_height) caps altitude to ~30m,
     * which stalls waypoint missions whose waypoints sit at or above that cap:
     * the aircraft climbs to ~29m, never reaches the waypoint altitude, the
     * first leg never completes, and the mission clock never starts.
     *
     * Mirrors the Python bridge force write in
     * src/atomlink/bridge/main.py (beginner_mode=off, limit=120m/500m).
     */
    private fun scheduleStartupFlightSettingsSync(generation: Int) {
        Thread({
            enqueueFlightSettingsRead("startup")
            Thread.sleep(300L)
            if (generation == sessionGeneration && writerRunning) {
                enqueueStartupFlightSettings()
            }
        }, "FlightSettingsStartupSync").start()
    }

    private fun scheduleStartupTelemetryRecovery(generation: Int) {
        Thread({
            Thread.sleep(STARTUP_TELEMETRY_RETRY_DELAY_MS)
            if (generation != sessionGeneration || !writerRunning) {
                return@Thread
            }
            if (!hasPrimaryTelemetry(latestTelemetrySnapshot)) {
                Log.w(TAG, "Startup telemetry incomplete; requeueing INIT and flight settings READ")
                enqueueInitFrame("startup_recovery")
                enqueueFlightSettingsRead("startup_recovery")
            }

            Thread.sleep(STARTUP_TELEMETRY_REOPEN_DELAY_MS)
            if (generation != sessionGeneration || !writerRunning || hasPrimaryTelemetry(latestTelemetrySnapshot)) {
                return@Thread
            }
            if (startupUsbRecoveryAttempts >= MAX_STARTUP_USB_RECOVERY_ATTEMPTS) {
                Log.w(TAG, "Startup telemetry still incomplete; recovery budget exhausted")
                return@Thread
            }
            startupUsbRecoveryAttempts += 1
            Log.w(TAG, "Startup telemetry still incomplete; reopening accessory (attempt $startupUsbRecoveryAttempts)")
            recoverAccessorySession(generation, "Startup telemetry recovery")
        }, "StartupTelemetryRecovery").start()
    }

    private fun enqueueInitFrame(reason: String) {
        if (usbTxQueue?.offer(INIT_FRAME, "init") == true) {
            Log.i(TAG, "Queued INIT for $reason")
        } else {
            Log.w(TAG, "Failed to queue INIT for $reason")
        }
    }

    private fun enqueueFlightSettingsRead(reason: String) {
        val frame = WaypointProtocol.buildFlightSettingsReadFrame()
        missionDebugLogger?.logTx(frame, "flight_settings_read")
        if (usbTxQueue?.offer(frame, "flight_settings_read") == true) {
            Log.i(TAG, "Queued flight settings READ for $reason")
        } else {
            Log.w(TAG, "Failed to queue flight settings READ for $reason")
        }
    }

    private fun enqueueStartupFlightSettings() {
        val settings = latestTelemetrySnapshot?.flightSettings
        val frame = WaypointProtocol.buildFlightSettingsFrame(
            droneSn = settings?.requestId ?: 0,
            limitHeight = 120,
            limitDistance = 500,
            returnHeight = settings?.returnHeightM ?: 30,
            beginnerMode = false,
            rockerMode = settings?.rockerMode ?: 0,
            lostAction = settings?.lostAction ?: 0,
            speedMode = settings?.speedMode?.takeIf { it in 1..2 } ?: 1,
        )
        missionDebugLogger?.logTx(frame, "flight_settings")
        if (usbTxQueue?.offer(frame, "flight_settings") == true) {
            Log.i(TAG, "Queued startup flight settings WRITE: beginner=off limit=120m/500m")
        } else {
            Log.w(TAG, "Failed to queue startup flight settings WRITE")
        }
    }

    private fun enqueueSafetyFlightSettings(reason: String) {
        val snapshot = latestTelemetrySnapshot
        val settings = snapshot?.flightSettings
        val now = SystemClock.elapsedRealtime()
        val settingsAgeMs = snapshot?.flightSettingsUpdatedAtMs
            ?.takeIf { it > 0L }
            ?.let { now - it }
        val settingsFresh = settingsAgeMs != null && settingsAgeMs <= FLIGHT_SETTINGS_SAFE_MAX_AGE_MS
        val alreadySafe = settingsFresh &&
            settings != null &&
            !settings.beginnerMode &&
            settings.limitHeightM >= 120 &&
            settings.limitDistanceM >= 500 &&
            settings.returnHeightM >= 30
        if (alreadySafe) {
            Log.i(
                TAG,
                "Flight settings already safe before $reason: " +
                    "beginner=off limit=${settings.limitHeightM}m/${settings.limitDistanceM}m " +
                    "return=${settings.returnHeightM}m age=${settingsAgeMs}ms",
            )
            return
        }

        if (settings != null && !settingsFresh) {
            Log.i(
                TAG,
                "Cached flight settings stale before $reason " +
                    "(age=${settingsAgeMs?.toString() ?: "unknown"}ms); forcing safety resend",
            )
        }

        val elapsed = now - lastSafetyFlightSettingsTxMs
        if (lastSafetyFlightSettingsTxMs != 0L && elapsed < SAFETY_FLIGHT_SETTINGS_MIN_RETRY_MS) {
            Log.i(TAG, "Skipping flight settings safety resend before $reason: last send ${elapsed}ms ago")
            return
        }
        lastSafetyFlightSettingsTxMs = now

        val frame = WaypointProtocol.buildFlightSettingsFrame(
            droneSn = settings?.requestId ?: 0,
            limitHeight = maxOf(settings?.limitHeightM ?: 120, 120),
            limitDistance = maxOf(settings?.limitDistanceM ?: 500, 500),
            returnHeight = settings?.returnHeightM ?: 30,
            beginnerMode = false,
            rockerMode = settings?.rockerMode ?: 0,
            lostAction = settings?.lostAction ?: 0,
            speedMode = settings?.speedMode?.takeIf { it in 1..2 } ?: 1,
        )
        missionDebugLogger?.logTx(frame, "flight_settings")
        if (usbTxQueue?.offer(frame, "flight_settings") == true) {
            Log.i(TAG, "Queued flight settings safety resend before $reason")
        } else {
            Log.w(TAG, "Failed to queue flight settings safety resend before $reason")
        }
    }

    private fun recoverAccessorySession(generation: Int, reason: String) {
        var shouldRecover = false
        synchronized(bridgeLock) {
            if (generation == sessionGeneration) {
                sessionGeneration += 1
                stopBridgeLocked(reason)
                usbSession?.close(reason, notify = false)
                shouldRecover = true
            }
        }
        if (!shouldRecover) {
            return
        }
        updateNotification("connecting", "Recovering accessory...")
        usbSession?.discoverAndRequestPermission()
    }

    private fun enqueuePendingFlightSettings() {
        val store = compatibilityParameters ?: return
        val result = tryEnqueuePendingFlightSettings(
            compatibilityParameters = store,
            snapshot = latestTelemetrySnapshot,
            offer = { frame, source -> usbTxQueue?.offer(frame, source) == true },
            logTx = { frame -> missionDebugLogger?.logTx(frame) },
        ) ?: return
        if (result.queued) {
            Log.i(TAG, "Queued flight settings WRITE: return_height=${result.returnHeightM}m")
        } else {
            Log.w(TAG, "Failed to queue flight settings WRITE: return_height=${result.returnHeightM}m")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AoA Bridge Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background service for USB AoA bridge"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun isMediaChannelAckFrame(payload: ByteArray): Boolean {
        if (payload.size < 7) return false
        if ((payload[0].toInt() and 0xFF) != 0xFF || (payload[1].toInt() and 0xFF) != 0xFE) return false
        val msgId = ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
        return msgId == 0x0012 || msgId == 0x1200
    }

    private fun bridgeStatusText(clientCount: Int): String {
        return "Bridge active, $clientCount client${if (clientCount != 1) "s" else ""}"
    }

    private fun publishStatus(state: String, text: String, rtspUri: String? = null) {
        latestStatus = text
        latestState = state
        if (!rtspUri.isNullOrBlank()) {
            latestRtspUri = rtspUri
        }
        val effectiveRtspUri = rtspUri?.takeIf { it.isNotBlank() } ?: latestRtspUri
        val intent = Intent(ACTION_STATUS_UPDATE).apply {
            putExtra(EXTRA_STATUS_TEXT, text)
            putExtra(EXTRA_STATUS_STATE, state)
            putExtra(EXTRA_CLIENT_COUNT, latestClientCount)
            putExtra(EXTRA_ACCESSORY_NAME, latestAccessoryName)
            if (effectiveRtspUri != null) putExtra(EXTRA_RTSP_URI, effectiveRtspUri)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun updateNotification(state: String, text: String, rtspUri: String? = null) {
        publishStatus(state, text, rtspUri)
        notification = buildNotification(text, rtspUri?.takeIf { it.isNotBlank() } ?: latestRtspUri)
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, notification!!)
    }

    private fun publishTelemetry(snapshot: TelemetrySnapshotLite) {
        latestTelemetrySnapshot = snapshot
        if (hasPrimaryTelemetry(snapshot)) {
            startupUsbRecoveryAttempts = 0
        }
        publishTelemetryText(composeTelemetryText(snapshot))
        publishHud(snapshot)
    }

    private fun updateMavlinkStatus(text: String) {
        latestMavlinkText = text
        publishTelemetryText(composeTelemetryText(latestTelemetrySnapshot))
    }

    private fun hasPrimaryTelemetry(snapshot: TelemetrySnapshotLite?): Boolean {
        return snapshot?.gps != null ||
            snapshot?.geo != null ||
            snapshot?.battery != null ||
            snapshot?.flightState != null ||
            snapshot?.flightSettings != null ||
            snapshot?.flightRevLog != null ||
            snapshot?.homePoint != null ||
            snapshot?.gimbal != null
    }

    private fun composeTelemetryText(snapshot: TelemetrySnapshotLite?): String {
        val base = snapshot?.toDisplayText() ?: "Waiting for local telemetry..."
        return "$base\n\n$latestMavlinkText"
    }

    private fun publishTelemetryText(text: String) {
        latestTelemetryText = text
        val intent = Intent(ACTION_TELEMETRY_UPDATE).apply {
            putExtra(EXTRA_TELEMETRY_TEXT, text)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun publishHud(snapshot: TelemetrySnapshotLite?) {
        // Throttle: broadcast at most once per 200ms to avoid UI jank.
        val now = SystemClock.elapsedRealtime()
        if (now - lastHudBroadcastMs < 200L) return
        lastHudBroadcastMs = now

        val gps = snapshot?.gps
        val flightState = snapshot?.flightState
        val decStats = videoController?.fullStats()?.decoderStats

        val intent = Intent(ACTION_HUD_UPDATE).apply {
            // Battery
            putExtra(EXTRA_HUD_BATTERY_PCT, gps?.batteryPct ?: -1)
            putExtra(EXTRA_HUD_VOLTAGE, gps?.voltage ?: -1.0)
            // GPS
            putExtra(EXTRA_HUD_GPS_SATS, gps?.satelliteCount ?: -1)
            // Altitude / distance
            putExtra(EXTRA_HUD_ALTITUDE, gps?.heightFromHomeM ?: -1.0)
            putExtra(EXTRA_HUD_DISTANCE, gps?.distFromHomeM ?: -1.0)
            // Heading
            putExtra(EXTRA_HUD_HEADING, gps?.headingDeg ?: -1.0)
            // Flight mode
            putExtra(
                EXTRA_HUD_FLIGHT_MODE,
                if (flightState != null) {
                    buildList {
                        if (flightState.waypointMode) add("WP")
                        if (flightState.returningHome) add("RTL")
                        if (flightState.landing) add("LAND")
                        if (flightState.takingOff) add("T/O")
                        if (flightState.followMode) add("FOLLOW")
                        if (flightState.orbitMode) add("ORBIT")
                        if (isEmpty()) add(flightState.attitudeMode)
                    }.joinToString(" ")
                } else {
                    null
                }
            )
            // Decoder state
            putExtra(
                EXTRA_HUD_DECODER_STATE,
                when (decStats?.state) {
                    DecoderState.READY -> "OK"
                    DecoderState.WAITING_FOR_PARAMS -> "WAIT"
                    DecoderState.FAILED -> "ERR"
                    else -> null
                }
            )
            putExtra(EXTRA_HUD_SOURCE_CODEC, decStats?.sourceCodec?.name)
            putExtra(
                EXTRA_HUD_RESOLUTION,
                if (decStats != null && decStats.width > 0 && decStats.height > 0) {
                    "${decStats.width}x${decStats.height}"
                } else {
                    null
                }
            )
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun buildNotification(text: String, rtspUri: String? = null): Notification {
        val stopIntent = Intent(this, AoABridgeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = android.app.PendingIntent.getService(
            this, 0, stopIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AoA Bridge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
        if (rtspUri != null) {
            builder.setSubText(rtspUri)
        }
        return builder.build()
    }
}
