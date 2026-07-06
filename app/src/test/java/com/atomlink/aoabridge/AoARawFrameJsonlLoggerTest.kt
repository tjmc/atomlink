package com.atomlink.aoabridge

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File

class AoARawFrameJsonlLoggerTest {

    private lateinit var tmpDir: File
    private lateinit var logger: AoARawFrameJsonlLogger

    @Before
    fun setUp() {
        tmpDir = File(System.getProperty("java.io.tmpdir"), "aoa_test_${System.nanoTime()}")
        tmpDir.mkdirs()
        logger = AoARawFrameJsonlLogger(tmpDir)
    }

    @Test
    fun createsLogFile() {
        assertTrue(logger.path.exists())
        assertTrue(logger.path.name.startsWith("aoa-raw-"))
        assertTrue(logger.path.name.endsWith(".jsonl"))
    }

    @Test
    fun logsRxFrame() {
        val payload = byteArrayOf(0xFF.toByte(), 0xFD.toByte(), 0x08.toByte(), 0x00.toByte(), 0x01.toByte(), 0x03.toByte(), 0x04.toByte(), 0x8D.toByte())
        // Use type 0x16 (telemetry_sec) — not in SAMPLE_RATES, so always logged
        logger.logRx(0x16, payload)

        val lines = logger.path.readLines()
        assertEquals(1, lines.size)
        val json = lines[0]
        assertTrue(json.contains("\"dir\":\"rx\""))
        assertTrue(json.contains("\"aoa_type\":\"0x16\""))
        assertTrue(json.contains("\"len\":8"))
        assertTrue(json.contains("\"payload_hex\":\"fffd08000103048d\""))
    }

    @Test
    fun logsTxFrame() {
        // Build a minimal AoA-wrapped frame: 16-byte header + 8-byte payload
        val wrapped = ByteArray(24)
        wrapped[0] = 0xFE.toByte() // magic
        wrapped[7] = 0x14.toByte() // AoA type (control)
        wrapped[15] = 8.toByte()   // payload length
        // payload at offset 16
        wrapped[16] = 0xFF.toByte()
        wrapped[17] = 0xFD.toByte()
        wrapped[18] = 0x08.toByte()
        wrapped[19] = 0x00.toByte()
        wrapped[20] = 0x01.toByte()
        wrapped[21] = 0x03.toByte()
        wrapped[22] = 0x04.toByte()
        wrapped[23] = 0x8D.toByte()

        logger.logTx(wrapped)

        val lines = logger.path.readLines()
        assertEquals(1, lines.size)
        val json = lines[0]
        assertTrue(json.contains("\"dir\":\"tx\""))
        assertTrue(json.contains("\"len\":8"))
        assertTrue(json.contains("\"payload_hex\":\"fffd08000103048d\""))
    }

    @Test
    fun samplesHighFrequencyTypes() {
        val payload = byteArrayOf(0x01, 0x02, 0x03)
        // Type 0x21 has sample rate 10 (log 1 out of 10)
        repeat(50) {
            logger.logRx(0x21, payload)
        }

        val lines = logger.path.readLines()
        // Should have logged ~5 frames (1/10 of 50)
        val rxLines = lines.filter { it.contains("\"dir\":\"rx\"") }
        assertTrue("Expected ~5 logged frames, got ${rxLines.size}", rxLines.size in 4..6)
    }

    @Test
    fun logsAllRareTypes() {
        val payload = byteArrayOf(0xAA.toByte(), 0xBB.toByte())
        // Type 0x16 (telemetry_sec) is not in SAMPLE_RATES, so all frames are logged
        repeat(20) {
            logger.logRx(0x16, payload)
        }

        val lines = logger.path.readLines()
        val rxLines = lines.filter { it.contains("\"dir\":\"rx\"") }
        assertEquals(20, rxLines.size)
    }

    @Test
    fun includesTimestamp() {
        // Use type 0x31 (fpv_misc) — not sampled
        logger.logRx(0x31, byteArrayOf(0x01))

        val lines = logger.path.readLines()
        assertTrue(lines.isNotEmpty())
        // Timestamp should be a reasonable Unix epoch (seconds)
        val tsMatch = """\"ts\":([\d.Ee+-]+)""".toRegex().find(lines[0])
        assertNotNull(tsMatch)
        val ts = tsMatch!!.groupValues[1].toDouble()
        val now = System.currentTimeMillis() / 1000.0
        assertTrue("Timestamp $ts is too far from now $now", kotlin.math.abs(ts - now) < 60.0)
    }

    @Test
    fun closeFlushesAndCloses() {
        // Use type 0x15 (camera_media) — not sampled
        logger.logRx(0x15, byteArrayOf(0x01))
        logger.close()

        // After close, further writes are silently dropped
        logger.logRx(0x15, byteArrayOf(0x02))

        val lines = logger.path.readLines()
        assertEquals(1, lines.size)
    }

    @Test
    fun handlesEmptyPayload() {
        // Use type 0x15 (camera_media) — not sampled
        logger.logRx(0x15, byteArrayOf())

        val lines = logger.path.readLines()
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("\"len\":0"))
        assertTrue(lines[0].contains("\"payload_hex\":\"\""))
    }
}
