package com.atomlink.aoabridge

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.InputStream
import java.io.OutputStream

class UsbAccessorySession(
    private val context: Context,
    private val listener: UsbSessionListener
) {
    interface UsbSessionListener {
        fun onAccessoryOpened(inputStream: InputStream, outputStream: OutputStream)
        fun onAccessoryClosed(reason: String)
        fun onPermissionDenied()
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private var pfd: ParcelFileDescriptor? = null
    private var accessory: UsbAccessory? = null

    val isOpen: Boolean get() = inputStream != null && outputStream != null

    val accessoryName: String? get() = accessory?.let { a ->
        val parts = mutableListOf<String>()
        if (!a.manufacturer.isNullOrEmpty()) parts.add(a.manufacturer)
        if (!a.model.isNullOrEmpty()) parts.add(a.model)
        if (parts.isEmpty()) return@let null
        val s = parts.joinToString(" ")
        val serial = a.serial
        if (!serial.isNullOrEmpty()) "$s (serial: $serial)" else s
    }

    @Synchronized
    fun discoverAndRequestPermission() {
        if (isOpen) {
            return
        }
        accessory = usbManager.accessoryList?.firstOrNull()
        if (accessory != null) {
            if (usbManager.hasPermission(accessory)) {
                doOpen()
            } else {
                requestPermission()
            }
        } else {
            listener.onAccessoryClosed("No accessory attached")
        }
    }

    @Synchronized
    fun openAccessory(): Boolean {
        if (isOpen) {
            return true
        }
        if (accessory == null) {
            accessory = usbManager.accessoryList?.firstOrNull()
        }
        val currentAccessory = accessory ?: run {
            listener.onAccessoryClosed("No accessory attached")
            return false
        }
        if (!usbManager.hasPermission(currentAccessory)) {
            requestPermission()
            return false
        }
        return doOpen()
    }

    private fun requestPermission() {
        val currentAccessory = accessory ?: run {
            listener.onAccessoryClosed("No accessory attached")
            return
        }
        val intent = Intent(context, UsbPermissionReceiver::class.java).apply {
            action = "com.atomlink.aoabridge.USB_PERMISSION"
            `package` = context.packageName
        }
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 0, intent, pendingFlags
        )
        usbManager.requestPermission(currentAccessory, pendingIntent)
    }

    @Synchronized
    private fun doOpen(): Boolean {
        if (isOpen) {
            return true
        }
        val currentAccessory = accessory ?: usbManager.accessoryList?.firstOrNull() ?: run {
            listener.onAccessoryClosed("No accessory attached")
            return false
        }
        accessory = currentAccessory
        if (!usbManager.hasPermission(currentAccessory)) {
            listener.onPermissionDenied()
            return false
        }
        try {
            pfd = usbManager.openAccessory(currentAccessory)
            if (pfd == null) {
                listener.onAccessoryClosed("openAccessory returned null")
                return false
            }
            inputStream = ParcelFileDescriptor.AutoCloseInputStream(pfd!!)
            outputStream = ParcelFileDescriptor.AutoCloseOutputStream(pfd!!)
            listener.onAccessoryOpened(inputStream!!, outputStream!!)
            return true
        } catch (e: Exception) {
            Log.e("UsbSession", "Failed to open accessory", e)
            listener.onAccessoryClosed(e.message ?: "unknown")
            return false
        }
    }

    @Synchronized
    fun close(reason: String = "explicit close", notify: Boolean = true) {
        val wasOpen = inputStream != null || outputStream != null || pfd != null
        try { inputStream?.close() } catch (_: Exception) {}
        try { outputStream?.close() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        inputStream = null
        outputStream = null
        pfd = null
        accessory = null
        if (notify && wasOpen) {
            listener.onAccessoryClosed(reason)
        }
    }
}
