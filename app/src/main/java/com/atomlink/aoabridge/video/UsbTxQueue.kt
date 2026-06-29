package com.atomlink.aoabridge.video

import java.util.concurrent.LinkedBlockingQueue

/**
 * Item enqueued for outbound USB transmission.
 *
 * @property inner The raw inner frame bytes (pre-AoA wrapping).
 * @property source Human-readable origin label (e.g. "companion", "heartbeat", "video_bootstrap").
 */
data class UsbTxItem(val inner: ByteArray, val source: String)

/**
 * Thread-safe bounded FIFO queue for all phone→USB writes.
 *
 * Provides a single serialization point so companion frames, local video
 * bootstrap frames, and heartbeats never race on the USB output stream.
 */
class UsbTxQueue(private val capacity: Int = 2048) {

    private val queue = LinkedBlockingQueue<UsbTxItem>(capacity)
    private val droppedCount = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Offer an item for transmission.  Drops the oldest item if the queue
     * is at capacity to prevent unbounded memory growth.
     *
     * Uses a bounded [LinkedBlockingQueue] so the capacity check is handled
     * by the queue.  Under contention the drop-and-retry is best-effort;
     * a concurrent offer may also evict, but frame loss under backpressure
     * is acceptable.
     *
     * @return true if accepted, false if dropped (queue was full).
     */
    fun offer(inner: ByteArray, source: String = "local"): Boolean {
        if (!queue.offer(UsbTxItem(inner, source))) {
            // Queue is full — best-effort drop oldest to make room.
            queue.poll()
            droppedCount.incrementAndGet()
            return queue.offer(UsbTxItem(inner, source))
        }
        return true
    }

    /**
     * Drain up to [maxItems] from the queue atomically (best-effort).
     *
     * @return List of items to send; empty if queue is empty.
     */
    fun drain(maxItems: Int = 64): List<UsbTxItem> {
        val batch = mutableListOf<UsbTxItem>()
        var count = 0
        while (count < maxItems) {
            val item = queue.poll() ?: break
            batch.add(item)
            count++
        }
        return batch
    }

    /** Current queue depth (approximate, concurrent). */
    val size: Int get() = queue.size

    /** Total items dropped due to backpressure. */
    val dropped: Long get() = droppedCount.get()
}
