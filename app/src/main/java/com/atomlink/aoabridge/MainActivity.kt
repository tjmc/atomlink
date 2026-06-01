package com.atomlink.aoabridge

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private val tv: TextView by lazy {
        TextView(this).apply {
            text = "AoA Bridge\nTap to start service"
            setPadding(32, 32, 32, 32)
            textSize = 18f
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(tv)
        handleIntent(intent)
        tv.setOnClickListener {
            ContextCompat.startForegroundService(this, Intent(this, AoABridgeService::class.java))
            Toast.makeText(this, "Service started", Toast.LENGTH_SHORT).show()
        }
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
        tv.text = "AoA Bridge\nStarting from USB accessory"
    }
}
