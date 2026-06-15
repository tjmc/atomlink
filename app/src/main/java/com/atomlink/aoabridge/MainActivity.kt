package com.atomlink.aoabridge

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private fun renderStatus(status: String) {
        tv.text = "AoA Bridge\n$status"
    }

    private val tv: TextView by lazy {
        TextView(this).apply {
            text = "AoA Bridge\nNo installed apps work with this USB accessory."
            setPadding(32, 32, 32, 32)
            textSize = 18f
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra(AoABridgeService.EXTRA_STATUS_TEXT) ?: return
            renderStatus(status)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(tv)
        handleIntent(intent)
        tv.setOnClickListener {
            renderStatus("Starting service...")
            ContextCompat.startForegroundService(this, Intent(this, AoABridgeService::class.java))
            Toast.makeText(this, "Service started", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        renderStatus(AoABridgeService.latestStatus)
        val filter = IntentFilter(AoABridgeService.ACTION_STATUS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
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

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            return
        }
        val serviceIntent = Intent(this, AoABridgeService::class.java).apply {
            action = AoABridgeService.ACTION_REDISCOVER_ACCESSORY
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        renderStatus("Starting from USB accessory")
    }
}
