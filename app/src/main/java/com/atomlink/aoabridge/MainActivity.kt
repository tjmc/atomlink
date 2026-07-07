package com.atomlink.aoabridge

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.ContextCompat.getColor
import androidx.core.content.FileProvider
import com.atomlink.aoabridge.debug.LogExport
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButton
import com.google.android.material.tabs.TabLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        private const val STATE_DETAILS_VISIBLE = "details_visible"
        private const val STATE_DETAILS_TAB = "details_tab"
        private const val VIDEO_UI_POLL_INTERVAL_MS = 500L
    }

    private val timeFormat by lazy {
        SimpleDateFormat("HH:mm:ss", Locale.US)
    }

    // Layout refs
    private val statusDot: View by lazy { findViewById<View>(R.id.statusDot) }
    private val statusText: TextView by lazy { findViewById<TextView>(R.id.statusText) }
    private val accessoryInfo: TextView by lazy { findViewById<TextView>(R.id.accessoryInfo) }
    private val telemetryInfo: TextView by lazy { findViewById<TextView>(R.id.telemetryInfo) }
    private val eventLog: TextView by lazy { findViewById<TextView>(R.id.eventLog) }
    private val logScrollView: ScrollView by lazy { findViewById<ScrollView>(R.id.logScrollView) }
    private val telemetryScrollView: ScrollView by lazy { findViewById<ScrollView>(R.id.telemetryScrollView) }
    private val startStopButton: MaterialButton by lazy { findViewById<MaterialButton>(R.id.startStopButton) }
    private val detailsButton: MaterialButton by lazy { findViewById<MaterialButton>(R.id.detailsButton) }
    private val closeDetailsButton: MaterialButton by lazy { findViewById<MaterialButton>(R.id.closeDetailsButton) }
    private val shareLogsButton: MaterialButton by lazy { findViewById<MaterialButton>(R.id.shareLogsButton) }
    private val videoSurface: SurfaceView by lazy { findViewById<SurfaceView>(R.id.videoSurface) }
    private val videoOverlay: TextView by lazy { findViewById<TextView>(R.id.videoOverlay) }
    private val detailsSheet: View by lazy { findViewById<View>(R.id.detailsSheet) }
    private val detailsTabs: TabLayout by lazy { findViewById<TabLayout>(R.id.detailsTabs) }
    private var detailsVisible = false
    private var selectedDetailsTab = 0
    private val detailsSheetBehavior by lazy { BottomSheetBehavior.from(detailsSheet) }
    private val videoUiPoller = object : Runnable {
        override fun run() {
            syncVideoUiFromService()
            videoSurface.postDelayed(this, VIDEO_UI_POLL_INTERVAL_MS)
        }
    }

    // HUD refs
    private val hudBattery: TextView by lazy { findViewById<TextView>(R.id.hudBattery) }
    private val hudVoltage: TextView by lazy { findViewById<TextView>(R.id.hudVoltage) }
    private val hudGpsSats: TextView by lazy { findViewById<TextView>(R.id.hudGpsSats) }
    private val hudAltitude: TextView by lazy { findViewById<TextView>(R.id.hudAltitude) }
    private val hudDistance: TextView by lazy { findViewById<TextView>(R.id.hudDistance) }
    private val hudHeading: TextView by lazy { findViewById<TextView>(R.id.hudHeading) }
    private val hudFlightMode: TextView by lazy { findViewById<TextView>(R.id.hudFlightMode) }

    // Video badges
    private val badgeCodec: TextView by lazy { findViewById<TextView>(R.id.badgeCodec) }
    private val badgeResolution: TextView by lazy { findViewById<TextView>(R.id.badgeResolution) }
    private val badgeDecoder: TextView by lazy { findViewById<TextView>(R.id.badgeDecoder) }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            AoABridgeService.setPreviewSurface(holder.surface)
        }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            AoABridgeService.setPreviewSurface(holder.surface)
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            AoABridgeService.setPreviewSurface(null)
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val text = intent?.getStringExtra(AoABridgeService.EXTRA_STATUS_TEXT) ?: return
            val state = intent.getStringExtra(AoABridgeService.EXTRA_STATUS_STATE)
            val accessory = intent.getStringExtra(AoABridgeService.EXTRA_ACCESSORY_NAME)
            updateUI(state, text, accessory)
            appendLog(text)
        }
    }

    private val telemetryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val text = intent?.getStringExtra(AoABridgeService.EXTRA_TELEMETRY_TEXT) ?: return
            updateTelemetry(text)
        }
    }

    private val hudReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            updateHud(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        detailsVisible = savedInstanceState?.getBoolean(STATE_DETAILS_VISIBLE, false) ?: false
        selectedDetailsTab = savedInstanceState?.getInt(STATE_DETAILS_TAB, 0) ?: 0
        setupDetailsSheet()
        handleIntent(intent)
        startStopButton.setOnClickListener {
            if (isServiceRunning()) {
                stopService(Intent(this, AoABridgeService::class.java).apply {
                    action = AoABridgeService.ACTION_STOP
                })
            } else {
                ContextCompat.startForegroundService(this, Intent(this, AoABridgeService::class.java))
            }
        }
        shareLogsButton.setOnClickListener {
            shareLatestLogs()
        }
        detailsButton.setOnClickListener {
            setDetailsVisible(!detailsVisible)
        }
        closeDetailsButton.setOnClickListener {
            setDetailsVisible(false)
        }
        videoSurface.holder.addCallback(surfaceCallback)
    }

    override fun onResume() {
        super.onResume()
        val statusFilter = IntentFilter(AoABridgeService.ACTION_STATUS_UPDATE)
        val telemetryFilter = IntentFilter(AoABridgeService.ACTION_TELEMETRY_UPDATE)
        val hudFilter = IntentFilter(AoABridgeService.ACTION_HUD_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, statusFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(telemetryReceiver, telemetryFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(hudReceiver, hudFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, statusFilter)
            registerReceiver(telemetryReceiver, telemetryFilter)
            registerReceiver(hudReceiver, hudFilter)
        }
        refreshUI()
        syncVideoUiFromService()
        videoSurface.removeCallbacks(videoUiPoller)
        videoSurface.post(videoUiPoller)
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(telemetryReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(hudReceiver) } catch (_: Exception) {}
        videoSurface.removeCallbacks(videoUiPoller)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_DETAILS_VISIBLE, detailsVisible)
        outState.putInt(STATE_DETAILS_TAB, selectedDetailsTab)
    }

    private fun refreshUI() {
        val state = AoABridgeService.latestState
        val text = AoABridgeService.latestStatus
        val accessory = AoABridgeService.latestAccessoryName
        updateUI(state, text, accessory)
        updateTelemetry(AoABridgeService.latestTelemetryText)
        syncVideoUiFromService()
        if (eventLog.text.isBlank()) {
            appendLog(text)
        }
    }

    private fun updateUI(state: String?, text: String, accessory: String?) {
        statusText.text = text
        statusDot.setBackgroundColor(getColor(this, when (state) {
            "running" -> R.color.status_running
            "connecting" -> R.color.status_connecting
            "starting" -> R.color.status_starting
            "error" -> R.color.status_error
            else -> R.color.status_idle
        }))

        if (!accessory.isNullOrEmpty()) {
            accessoryInfo.text = getString(R.string.accessory_format, accessory)
            accessoryInfo.visibility = View.VISIBLE
        } else {
            accessoryInfo.visibility = View.GONE
        }

        val running = isServiceRunning()
        startStopButton.text = if (running) getString(R.string.btn_stop) else getString(R.string.btn_start)
        startStopButton.backgroundTintList = ColorStateList.valueOf(
            getColor(this, if (running) R.color.button_danger_bg else R.color.button_primary_bg)
        )
        startStopButton.strokeColor = ColorStateList.valueOf(
            getColor(this, if (running) R.color.button_danger_stroke else R.color.button_primary_stroke)
        )
        startStopButton.setTextColor(getColor(this, R.color.hud_text))
    }

    private fun updateTelemetry(text: String) {
        telemetryInfo.text = text
    }

    private fun updateHud(intent: Intent) {
        // Battery
        val batteryPct = intent.getIntExtra(AoABridgeService.EXTRA_HUD_BATTERY_PCT, -1)
        val voltage = intent.getDoubleExtra(AoABridgeService.EXTRA_HUD_VOLTAGE, -1.0)
        hudBattery.text = if (batteryPct >= 0) "$batteryPct%" else "--%"
        hudVoltage.text = if (voltage >= 0) String.format(Locale.US, "%.1f V", voltage) else "-- V"

        // GPS
        val gpsSats = intent.getIntExtra(AoABridgeService.EXTRA_HUD_GPS_SATS, -1)
        hudGpsSats.text = if (gpsSats >= 0) "$gpsSats" else "--"

        // Altitude
        val altitude = intent.getDoubleExtra(AoABridgeService.EXTRA_HUD_ALTITUDE, -1.0)
        hudAltitude.text = if (altitude >= 0) String.format(Locale.US, "%.0f m", altitude) else "-- m"

        // Distance
        val distance = intent.getDoubleExtra(AoABridgeService.EXTRA_HUD_DISTANCE, -1.0)
        hudDistance.text = if (distance >= 0) String.format(Locale.US, "%.0f m", distance) else "-- m"

        // Heading
        val heading = intent.getDoubleExtra(AoABridgeService.EXTRA_HUD_HEADING, -1.0)
        hudHeading.text = if (heading >= 0) String.format(Locale.US, "%.0f°", heading) else "--°"

        // Flight mode
        val flightMode = intent.getStringExtra(AoABridgeService.EXTRA_HUD_FLIGHT_MODE)
        hudFlightMode.text = flightMode ?: "--"

        val decoderState = intent.getStringExtra(AoABridgeService.EXTRA_HUD_DECODER_STATE)
        val codec = intent.getStringExtra(AoABridgeService.EXTRA_HUD_SOURCE_CODEC)
        val resolution = intent.getStringExtra(AoABridgeService.EXTRA_HUD_RESOLUTION)
        applyVideoHud(
            previewActive = decoderState != null || codec != null || resolution != null,
            decoderState = decoderState,
            codec = codec,
            resolution = resolution,
        )
    }

    private fun setupDetailsSheet() {
        configureDetailsSheetHeight()
        detailsSheetBehavior.isHideable = true
        detailsSheetBehavior.isDraggable = false
        detailsSheetBehavior.skipCollapsed = true
        detailsSheetBehavior.state = if (detailsVisible) BottomSheetBehavior.STATE_EXPANDED else BottomSheetBehavior.STATE_HIDDEN
        detailsTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                selectedDetailsTab = tab.position
                applyDetailsTab(selectedDetailsTab)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        detailsSheetBehavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                detailsVisible = newState != BottomSheetBehavior.STATE_HIDDEN
                syncDetailsButton()
            }
            override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
        })
        detailsTabs.getTabAt(selectedDetailsTab)?.select() ?: detailsTabs.getTabAt(0)?.select()
        applyDetailsTab(selectedDetailsTab)
        syncDetailsButton()
    }

    private fun setDetailsVisible(visible: Boolean) {
        detailsVisible = visible
        detailsSheetBehavior.state = if (visible) BottomSheetBehavior.STATE_EXPANDED else BottomSheetBehavior.STATE_HIDDEN
        syncDetailsButton()
    }

    private fun syncDetailsButton() {
        detailsButton.text = getString(R.string.btn_details)
        detailsButton.contentDescription = getString(
            if (detailsVisible) R.string.btn_hide_details else R.string.btn_details
        )
    }

    private fun configureDetailsSheetHeight() {
        val density = resources.displayMetrics.density
        val screenHeight = resources.displayMetrics.heightPixels
        val minHeight = (280f * density).toInt()
        val maxHeight = (520f * density).toInt()
        val targetHeight = (screenHeight * 0.6f).toInt().coerceIn(minHeight, maxHeight)
        detailsSheet.layoutParams = detailsSheet.layoutParams.apply {
            height = targetHeight
        }
    }

    private fun applyDetailsTab(index: Int) {
        telemetryScrollView.visibility = if (index == 0) View.VISIBLE else View.GONE
        logScrollView.visibility = if (index == 1) View.VISIBLE else View.GONE
        if (index == 1) {
            logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun syncVideoUiFromService() {
        val snap = AoABridgeService.currentVideoHudSnapshot()
        applyVideoHud(
            previewActive = snap.previewActive,
            decoderState = snap.decoderState,
            codec = snap.codec,
            resolution = snap.resolution,
        )
    }

    private fun applyVideoHud(
        previewActive: Boolean,
        decoderState: String?,
        codec: String?,
        resolution: String?,
    ) {
        if (codec != null) {
            badgeCodec.text = codec
            badgeCodec.visibility = View.VISIBLE
        } else {
            badgeCodec.visibility = View.GONE
        }

        if (resolution != null) {
            badgeResolution.text = resolution
            badgeResolution.visibility = View.VISIBLE
        } else {
            badgeResolution.visibility = View.GONE
        }

        if (decoderState != null) {
            badgeDecoder.text = decoderState
            badgeDecoder.visibility = View.VISIBLE
        } else {
            badgeDecoder.visibility = View.GONE
        }

        videoOverlay.visibility = if (previewActive) View.GONE else View.VISIBLE
    }

    private fun appendLog(text: String) {
        val time = timeFormat.format(Date())
        eventLog.append("$time $text\n")
        val logText = eventLog.text
        if (logText.count { it == '\n' } > 50) {
            val lines = logText.trimEnd('\n').split("\n").drop(10)
            eventLog.text = lines.joinToString("\n", postfix = "\n")
        }
        logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            return
        }
        val serviceIntent = Intent(this, AoABridgeService::class.java).apply {
            action = AoABridgeService.ACTION_REDISCOVER_ACCESSORY
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun shareLatestLogs() {
        val files = LogExport.latestJsonlLogs(filesDir)
        if (files.isEmpty()) {
            appendLog(getString(R.string.logs_none_found))
            return
        }

        val uris = ArrayList<Uri>(files.size)
        for (file in files) {
            uris += FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        }

        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uris.first())
                putExtra(Intent.EXTRA_SUBJECT, files.first().name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "text/plain"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.logs_share_subject))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        appendLog(getString(R.string.logs_sharing, files.joinToString { it.name }))
        startActivity(Intent.createChooser(intent, getString(R.string.logs_share_chooser_title)))
    }

    private fun isServiceRunning(): Boolean {
        return AoABridgeService.isRunning
    }
}
