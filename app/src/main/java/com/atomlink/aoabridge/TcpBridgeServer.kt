package com.atomlink.aoabridge

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class TcpBridgeServer(
    private val context: Context,
    private val port: Int,
    val framing: AoAFraming,
    private val usbSession: UsbAccessorySession
) {
    companion object {
        private const val TAG = "TcpBridgeServer"
        private const val MAX_QUEUE_SIZE = 1000
        private const val CLIENT_OUT_QUEUE_CAP = 500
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
        val inputStream: InputStream,
        val outQueue: LinkedBlockingQueue<ByteArray> = LinkedBlockingQueue(CLIENT_OUT_QUEUE_CAP),
        val writerRunning: AtomicBoolean = AtomicBoolean(true),
        var writerThread: Thread? = null
    )

    fun start() {
        running = true
        Thread { runServer() }.start()
    }

    fun stop() {
        running = false
        serverSocket?.close()
        synchronized(clients) {
            clients.forEach { handle ->
                handle.writerRunning.set(false)
                handle.writerThread?.interrupt()
                try { handle.socket.close() } catch (_: Exception) {}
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
        handle.writerThread = Thread { writeLoop(handle) }.also { it.start() }
    }

    /**
     * Blocking outbound writer thread per client.
     * Uses [LinkedBlockingQueue.take] to wait for frames, avoiding poll+sleep spin.
     * Decouples broadcast writes from the USB reader thread.
     */
    private fun writeLoop(handle: ClientHandle) {
        try {
            while (handle.writerRunning.get()) {
                val frame = try {
                    handle.outQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                try {
                    handle.outputStream.write(frame)
                    handle.outputStream.flush()
                } catch (e: Exception) {
                    Log.w(TAG, "Client write error: ${e.message}")
                    handle.writerRunning.set(false)
                    // removeClient may interrupt this writer thread; break exits cleanly.
                    removeClient(handle)
                    break
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun readFromClient(handle: ClientHandle) {
        val readBuffer = ByteArray(65536)
        val pending = ByteArrayOutputStream()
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
                pending.write(readBuffer, 0, count)
                while (true) {
                    val buf = pending.toByteArray()
                    if (buf.size < 4) break
                    val frameLen = ByteBuffer.wrap(buf, 0, 4).int
                    if (frameLen <= 0 || frameLen > 10000) {
                        Log.w(TAG, "Invalid frame length: $frameLen, skipping one byte")
                        // Skip one byte: drain it from the ByteArrayOutputStream
                        val tmp = buf.copyOfRange(1, buf.size)
                        pending.reset()
                        pending.write(tmp)
                        continue
                    }
                    if (buf.size < 4 + frameLen) break
                    val frame = buf.copyOfRange(4, 4 + frameLen)
                    // Advance past consumed bytes
                    val remaining = buf.copyOfRange(4 + frameLen, buf.size)
                    pending.reset()
                    if (remaining.isNotEmpty()) {
                        pending.write(remaining)
                    }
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

    /**
     * Enqueue a frame for broadcast to all TCP clients.
     * Non-blocking — each client has its own writer thread draining from [ClientHandle.outQueue].
     */
    fun broadcastAoAFrame(frame: ByteArray) {
        synchronized(clients) {
            clients.forEach { handle ->
                if (!handle.outQueue.offer(frame)) {
                    // Bounded queue full — drop oldest frame to prevent OOM.
                    handle.outQueue.poll()
                    handle.outQueue.offer(frame)
                }
            }
        }
    }

    fun getPendingFrames(): List<ByteArray> {
        synchronized(queueLock) {
            return clientQueue.toList().also { clientQueue.clear() }
        }
    }

    private fun removeClient(handle: ClientHandle) {
        handle.writerRunning.set(false)
        handle.writerThread?.interrupt()
        try { handle.socket.close() } catch (_: Exception) {}
        synchronized(clients) {
            clients.remove(handle)
        }
        onClientCountChanged?.invoke(clients.size)
        Log.i(TAG, "Client removed")
    }
}
