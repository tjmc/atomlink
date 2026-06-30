package com.atomlink.aoabridge

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.ContextCompat.getColor
import androidx.core.content.FileProvider
import androidx.core.widget.NestedScrollView
import com.atomlink.aoabridge.debug.LogExport
import com.google.android.material.button.MaterialButton

class MainActivity : Activity() {

    private val timeFormat by lazy {
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
    }

    private val mainScrollView: NestedScrollView by lazy { findViewById<NestedScrollView>(R.id.mainScrollView) }
    private val statusDot: View by lazy { findViewById<View>(R.id.statusDot) }
    private val statusText: TextView by lazy { findViewById<TextView>(R.id.statusText) }
    private val accessoryInfo: TextView by lazy { findViewById<TextView>(R.id.accessoryInfo) }
    private val telemetryInfo: TextView by lazy { findViewById<TextView>(R.id.telemetryInfo) }
    private val eventLog: TextView by lazy { findViewById<TextView>(R.id.eventLog) }
    private val startStopButton: MaterialButton by lazy { findViewById<MaterialButton>(R.id.startStopButton) }
    private val shareLogsButton: MaterialButton by lazy { findViewById<MaterialButton>(R.id.shareLogsButton) }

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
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
    }

    override fun onResume() {
        super.onResume()
        val statusFilter = IntentFilter(AoABridgeService.ACTION_STATUS_UPDATE)
        val telemetryFilter = IntentFilter(AoABridgeService.ACTION_TELEMETRY_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, statusFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(telemetryReceiver, telemetryFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, statusFilter)
            registerReceiver(telemetryReceiver, telemetryFilter)
        }
        refreshUI()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(telemetryReceiver) } catch (_: Exception) {}
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun refreshUI() {
        val state = AoABridgeService.latestState
        val text = AoABridgeService.latestStatus
        val accessory = AoABridgeService.latestAccessoryName
        updateUI(state, text, accessory)
        updateTelemetry(AoABridgeService.latestTelemetryText)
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
            accessoryInfo.text = "Accessory: $accessory"
            accessoryInfo.visibility = View.VISIBLE
        } else {
            accessoryInfo.visibility = View.GONE
        }

        val running = isServiceRunning()
        startStopButton.text = if (running) getString(R.string.btn_stop) else getString(R.string.btn_start)
    }

    private fun updateTelemetry(text: String) {
        telemetryInfo.text = text
    }

    private fun appendLog(text: String) {
        val time = timeFormat.format(java.util.Date())
        eventLog.append("$time $text\n")
        val logText = eventLog.text
        if (logText.count { it == '\n' } > 50) {
            val lines = logText.trimEnd('\n').split("\n").drop(10)
            eventLog.text = lines.joinToString("\n", postfix = "\n")
        }
        mainScrollView.post {
            mainScrollView.fullScroll(View.FOCUS_DOWN)
        }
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
