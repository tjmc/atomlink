package com.atomlink.aoabridge.video

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression guard for the TCP interleaved teardown fix.
 *
 * Scenario:
 *  - RTSP client is connected over TCP interleaved.
 *  - Client stops reading (backpressure), so the phone's TCP send buffer fills
 *    and the sender's `OutputStream.write()` blocks.
 *  - Something asks the server to disconnect (stop(), TEARDOWN, client
 *    replacement).
 *
 * Before the fix, [RtspServer.createTcpInterleavedPacketizer] wired the
 * packetizer's `closeTarget` to a no-op, so:
 *  - `AsyncAccessUnitSender.close()` interrupted the worker, but the native
 *    socket write did not unblock, and `join(250)` timed out — the sender
 *    thread leaked.
 *
 * After the fix, `closeTarget` closes the underlying RTSP control socket,
 * which unblocks the write with `SocketException` and lets the worker exit.
 *
 * This test uses the same [RtspServer.createTcpInterleavedPacketizer] factory
 * that `buildTcpInterleavedClient` uses in production, so if someone changes
 * that factory's `closeTarget` back to a no-op the test will fail.
 */
class RtspTcpDisconnectUnblocksSenderTest {

    @Test
    fun senderWorkerExitsWhenTcpDisconnectClosesControlSocket() {
        val server = ServerSocket(0)
        val writeSocket = Socket()
        writeSocket.tcpNoDelay = true
        // Small send buffer forces write() to block quickly under backpressure.
        writeSocket.sendBufferSize = 8192
        writeSocket.connect(server.localSocketAddress)
        val readSocket = server.accept()
        readSocket.tcpNoDelay = true
        // Deliberately never read on readSocket, so writeSocket's send buffer
        // fills and the sender's OutputStream.write() blocks.

        val output = writeSocket.getOutputStream()
        val firstSendEntered = CountDownLatch(1)

        val rtspServer = RtspServer(port = 0, onAccessUnit = {})

        // Production wiring: identical factory used by buildTcpInterleavedClient.
        val packetizer = rtspServer.createTcpInterleavedPacketizer(
            controlSocket = writeSocket,
            writeInterleaved = { packet ->
                firstSendEntered.countDown()
                // Write enough bytes to saturate the send buffer so that at
                // least one subsequent write blocks in native I/O.
                repeat(64) {
                    output.write(packet)
                    output.write(ByteArray(60_000))
                    output.flush()
                }
            },
        )

        val threadName = "RtspTcpDisconnectTestSender"
        val sender = AsyncAccessUnitSender(
            queueCapacity = 4,
            sendAccessUnit = { au -> packetizer.sendAccessUnit(au) },
            closeSendTarget = { packetizer.close() },
            threadName = threadName,
        )

        try {
            assertTrue(sender.offer(testAu(1)))
            assertTrue(
                "sender worker must enter its first packetSink write",
                firstSendEntered.await(2, TimeUnit.SECONDS)
            )
            // Give the write loop time to saturate the send buffer and block
            // inside a native socket write.
            Thread.sleep(300)

            val workerBefore = findThread(threadName)
            assertTrue(
                "worker should exist and be alive before close",
                workerBefore != null && workerBefore.isAlive
            )

            // Simulate disconnect() close chain:
            //   sender.close() -> closeSendTarget -> packetizer.close() ->
            //   closeTarget -> socket.close().
            val closeStart = System.nanoTime()
            sender.close()
            val closeElapsedMs = (System.nanoTime() - closeStart) / 1_000_000

            // The internal join(250) inside sender.close() is best-effort.
            // Give the worker a small grace period to unwind after SocketException.
            val deadline = System.currentTimeMillis() + 1_500
            while (findThread(threadName)?.isAlive == true && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }

            val workerAfter = findThread(threadName)
            assertFalse(
                "worker thread should exit after TCP disconnect closes the control socket " +
                    "(close_elapsed_ms=$closeElapsedMs, alive=${workerAfter?.isAlive}); " +
                    "if this fails, createTcpInterleavedPacketizer's closeTarget likely " +
                    "regressed to a no-op.",
                workerAfter?.isAlive == true
            )
        } finally {
            try { writeSocket.close() } catch (_: Exception) {}
            try { readSocket.close() } catch (_: Exception) {}
            try { server.close() } catch (_: Exception) {}
        }
    }

    private fun findThread(name: String): Thread? {
        return Thread.getAllStackTraces().keys.firstOrNull { it.name == name }
    }

    private fun testAu(ptsUs: Long): EncodedAccessUnit {
        return EncodedAccessUnit(
            data = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x61, 0x9A.toByte(), 0x10),
            isKeyFrame = false,
            ptsUs = ptsUs,
        )
    }
}
