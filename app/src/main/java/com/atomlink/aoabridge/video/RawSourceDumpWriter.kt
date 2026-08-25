package com.atomlink.aoabridge.video

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug-only raw source-video dump writer.
 *
 * Writes the source Annex-B byte stream (H.264 or H.265, whatever the drone is
 * emitting) to app-private storage for offline inspection with `ffplay` /
 * `ffprobe`. Disabled by default. Bounded by max file size. Runs on a dedicated
 * writer thread with a bounded queue so it cannot block the USB reader thread
 * or the h12 assembler hot path.
 *
 * File layout: `<filesDir>/video-dump/source-YYYYMMDD-HHmmss.<ext>`
 *
 * See `atom_docs/docs/plans/2026-08-25-minimal-rtsp-stability-plan.md`.
 */
class RawSourceDumpWriter(
    filesDir: File,
    extension: String,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
) {

    companion object {
        private const val TAG = "RawSourceDump"
        const val DEFAULT_MAX_BYTES: Long = 256L * 1024L * 1024L // 256 MiB
        private const val DEFAULT_QUEUE_CAPACITY = 128
    }

    val file: File
    private val queue = ArrayBlockingQueue<ByteArray>(queueCapacity)
    private val running = AtomicBoolean(true)
    private val closed = AtomicBoolean(false)
    private var thread: Thread? = null
    @Volatile private var bytesWritten: Long = 0
    @Volatile private var droppedChunks: Long = 0
    @Volatile private var writeErrors: Long = 0

    init {
        val dir = File(filesDir, "video-dump").apply { mkdirs() }
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        file = File(dir, "source-$ts.$extension")
    }

    fun start() {
        val t = Thread({ runWriter() }, "video-dump-writer").apply {
            isDaemon = true
        }
        thread = t
        t.start()
        Log.i(TAG, "Raw source dump started: ${file.absolutePath} max_bytes=$maxBytes")
    }

    /**
     * Non-blocking offer. Drops the chunk if the writer thread is behind.
     * Safe to call from the USB reader thread.
     */
    fun offer(bytes: ByteArray) {
        if (!running.get()) return
        // copy is not needed if caller does not mutate; h12 payload is already
        // a fresh array. Skip defensive copy to avoid extra allocation.
        if (!queue.offer(bytes)) {
            droppedChunks++
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        thread?.interrupt()
        thread?.join(1000)
    }

    fun stats(): Stats = Stats(
        path = file.absolutePath,
        bytesWritten = bytesWritten,
        droppedChunks = droppedChunks,
        writeErrors = writeErrors,
        capped = closed.get(),
    )

    data class Stats(
        val path: String,
        val bytesWritten: Long,
        val droppedChunks: Long,
        val writeErrors: Long,
        val capped: Boolean,
    )

    private fun runWriter() {
        try {
            FileOutputStream(file, false).use { out ->
                while (running.get() || queue.isNotEmpty()) {
                    val chunk = try {
                        queue.take()
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (closed.get()) continue
                    val remaining = maxBytes - bytesWritten
                    if (remaining <= 0) {
                        closed.set(true)
                        Log.w(TAG, "Raw dump reached cap of $maxBytes bytes; stopping writes")
                        continue
                    }
                    val toWrite = if (chunk.size <= remaining) chunk.size else remaining.toInt()
                    try {
                        out.write(chunk, 0, toWrite)
                        bytesWritten += toWrite
                        if (toWrite < chunk.size) {
                            closed.set(true)
                            Log.w(TAG, "Raw dump hit cap mid-chunk; stopping")
                        }
                    } catch (e: Exception) {
                        writeErrors++
                        Log.w(TAG, "Raw dump write failed: ${e.message}")
                    }
                }
                try { out.flush() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.e(TAG, "Raw dump writer failed to open ${file.absolutePath}: ${e.message}")
        } finally {
            Log.i(TAG, "Raw source dump stopped: bytes=$bytesWritten dropped=$droppedChunks errors=$writeErrors path=${file.absolutePath}")
        }
    }
}
