package com.atomlink.aoabridge

import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.ContextCompat.getColor
import com.google.android.material.button.MaterialButton

class MainActivity : Activity() {

    private val timeFormat by lazy {
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
    }

    private val statusDot: View by lazy { findViewById<View>(R.id.statusDot) }
    private val statusText: TextView by lazy { findViewById<TextView>(R.id.statusText) }
    private val accessoryInfo: TextView by lazy { findViewById<TextView>(R.id.accessoryInfo) }
    private val eventLog: TextView by lazy { findViewById<TextView>(R.id.eventLog) }
    private val startStopButton: MaterialButton by lazy { findViewById<MaterialButton>(R.id.startStopButton) }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val text = intent?.getStringExtra(AoABridgeService.EXTRA_STATUS_TEXT) ?: return
            val state = intent.getStringExtra(AoABridgeService.EXTRA_STATUS_STATE)
            val accessory = intent.getStringExtra(AoABridgeService.EXTRA_ACCESSORY_NAME)
            updateUI(state, text, accessory)
            appendLog(text)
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
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(AoABridgeService.ACTION_STATUS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
        refreshUI()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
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

    private fun appendLog(text: String) {
        val time = timeFormat.format(java.util.Date())
        eventLog.append("$time $text\n")
        val text = eventLog.text
        if (text.count { it == '\n' } > 50) {
            val lines = text.trimEnd('\n').split("\n").drop(10)
            eventLog.text = lines.joinToString("\n", postfix = "\n")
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

    private fun isServiceRunning(): Boolean {
        val serviceManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (service in serviceManager.getRunningServices(Int.MAX_VALUE)) {
            if (AoABridgeService::class.java.name == service.service.className) {
                return true
            }
        }
        return false
    }
}
