package com.atomlink.aoabridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat

class UsbPermissionReceiver : BroadcastReceiver() {

    companion object {
        const val EXTRA_PERMISSION_GRANTED = "permission_granted"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val service = Intent(context, AoABridgeService::class.java)
        if (intent.action == UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            service.action = AoABridgeService.ACTION_REDISCOVER_ACCESSORY
            ContextCompat.startForegroundService(context, service)
            return
        }

        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
        service.apply {
            putExtra(EXTRA_PERMISSION_GRANTED, granted)
        }
        ContextCompat.startForegroundService(context, service)
    }
}
