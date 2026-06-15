package com.atomlink.aoabridge

import android.content.Context
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

class TcpBridgeServer(
    private val context: Context,
    private val port: Int,
    val framing: AoAFraming,
    private val usbSession: UsbAccessorySession
) {
    companion object {
        private const val TAG = "TcpBridgeServer"
        private const val MAX_QUEUE_SIZE = 1000
    }

    var onClientCountChanged: ((Int) -> Unit)? = null

    private var serverSocket: ServerSocket? = null
    private var running = false
    private val clients = mutableListOf<ClientHandle>()
    private val clientQueue = mutableListOf<ByteArray>()
    private val queueLock = Any()

    data class ClientHandle(
        val socket: Socket,
        val outputStream: OutputStream,
        val inputStream: InputStream
    )

    fun start() {
        running = true
        Thread { runServer() }.start()
    }

    fun stop() {
        running = false
        serverSocket?.close()
        synchronized(clients) {
            clients.forEach {
                it.socket.close()
            }
            clients.clear()
        }
    }

    private fun runServer() {
        try {
            serverSocket = ServerSocket(port, 5, InetAddress.getByName("0.0.0.0"))
            Log.i(TAG, "TCP server listening on port $port")
            while (running) {
                try {
                    val clientSocket = serverSocket?.accept()
                    if (clientSocket != null) {
                        clientSocket.tcpNoDelay = true
                        Log.i(TAG, "Client connected")
                        addClient(clientSocket)
                    }
                } catch (e: Exception) {
                    if (running) {
                        Log.w(TAG, "Accept error: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Server error: ${e.message}")
        }
    }

    private fun addClient(socket: Socket) {
        val handle = ClientHandle(
            socket,
            socket.getOutputStream(),
            socket.getInputStream()
        )
        synchronized(clients) {
            clients.add(handle)
        }
        onClientCountChanged?.invoke(clients.size)
        Thread { readFromClient(handle) }.start()
    }

    private fun readFromClient(handle: ClientHandle) {
        val readBuffer = ByteArray(65536)
        var pending = ByteArray(0)
        try {
            while (running) {
                val count = handle.inputStream.read(readBuffer)
                if (count < 0) {
                    removeClient(handle)
                    break
                }
                if (count == 0) {
                    continue
                }
                pending += readBuffer.copyOf(count)
                while (pending.size >= 4) {
                    val frameLen = ByteBuffer.wrap(pending, 0, 4).int
                    if (frameLen <= 0 || frameLen > 10000) {
                        Log.w(TAG, "Invalid frame length: $frameLen, skipping one byte")
                        pending = pending.copyOfRange(1, pending.size)
                        continue
                    }
                    if (pending.size < 4 + frameLen) {
                        break
                    }
                    val frame = pending.copyOfRange(4, 4 + frameLen)
                    pending = pending.copyOfRange(4 + frameLen, pending.size)
                    synchronized(queueLock) {
                        if (clientQueue.size < MAX_QUEUE_SIZE) {
                            clientQueue.add(frame)
                        } else {
                            Log.w(TAG, "Queue full, dropping frame")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Client read error: ${e.message}")
            removeClient(handle)
        }
    }

    fun broadcastAoAFrame(frame: ByteArray) {
        val dead = mutableListOf<ClientHandle>()
        synchronized(clients) {
            clients.forEach { handle ->
                try {
                    handle.outputStream.write(frame)
                    handle.outputStream.flush()
                } catch (e: Exception) {
                    Log.w(TAG, "Broadcast write error: ${e.message}")
                    dead.add(handle)
                }
            }
        }
        dead.forEach { removeClient(it) }
    }

    fun getPendingFrames(): List<ByteArray> {
        synchronized(queueLock) {
            return clientQueue.toList().also { clientQueue.clear() }
        }
    }

    private fun removeClient(handle: ClientHandle) {
        synchronized(clients) {
            clients.remove(handle)
        }
        try { handle.socket.close() } catch (_: Exception) {}
        onClientCountChanged?.invoke(clients.size)
        Log.i(TAG, "Client removed")
    }
}
