package com.atomlink.aoabridge.remoteid

import com.atomlink.aoabridge.telemetry.RemoteIdConfigLite
import com.atomlink.aoabridge.telemetry.RemoteIdEntryLite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class RemoteIdManagerTest {

    @Test
    fun basicIdAndOperatorIdQueueWritesAfterReadbackSeedsConfig() {
        val frames = mutableListOf<ByteArray>()
        val manager = RemoteIdManager(
            sendFrame = {
                frames += it.copyOf()
                true
            },
        )

        manager.onBasicId(
            targetSystem = 1u,
            targetComponent = 236u,
            uasId = asciiBytes("SN789"),
            idType = "SERIAL_NUMBER",
        )
        assertTrue(frames.isEmpty())

        manager.onRemoteIdConfig(
            RemoteIdConfigLite(
                entries = listOf(
                    RemoteIdEntryLite(
                        regionCode = "US",
                        registryId = "REG123",
                        operatorId = "",
                        selfId = "",
                        ridType = 2,
                    )
                )
            )
        )
        manager.onOperatorId(
            targetSystem = 1u,
            targetComponent = 236u,
            operatorId = "OP456",
        )

        assertEquals(2, frames.size)
        assertTrue(frameJson(frames[0]).contains("\"registry_id\":\"REG123\""))
        assertTrue(frameJson(frames[0]).contains("\"self_id\":\"SN789\""))
        assertTrue(frameJson(frames[0]).contains("\"operator_id\":\"\""))
        assertTrue(frameJson(frames[1]).contains("\"self_id\":\"SN789\""))
        assertTrue(frameJson(frames[1]).contains("\"operator_id\":\"OP456\""))
    }

    @Test
    fun duplicateValuesDoNotResend() {
        val frames = mutableListOf<ByteArray>()
        val manager = RemoteIdManager(
            sendFrame = {
                frames += it.copyOf()
                true
            },
        )
        manager.onRemoteIdConfig(
            RemoteIdConfigLite(
                entries = listOf(
                    RemoteIdEntryLite(
                        regionCode = "US",
                        registryId = "REG123",
                        operatorId = "",
                        selfId = "",
                        ridType = 2,
                    )
                )
            )
        )

        manager.onBasicId(1u, 236u, asciiBytes("SN789"), "SERIAL_NUMBER")
        manager.onBasicId(1u, 236u, asciiBytes("SN789"), "SERIAL_NUMBER")
        manager.onOperatorId(1u, 236u, "OP456")
        manager.onOperatorId(1u, 236u, "OP456")

        assertEquals(2, frames.size)
    }

    @Test
    fun wrongTargetIsIgnored() {
        val frames = mutableListOf<ByteArray>()
        val manager = RemoteIdManager(
            sendFrame = {
                frames += it.copyOf()
                true
            },
        )
        manager.onRemoteIdConfig(
            RemoteIdConfigLite(
                entries = listOf(
                    RemoteIdEntryLite(
                        regionCode = "US",
                        registryId = "REG123",
                        operatorId = "",
                        selfId = "",
                        ridType = 2,
                    )
                )
            )
        )

        manager.onBasicId(2u, 236u, asciiBytes("SN789"), "SERIAL_NUMBER")
        manager.onOperatorId(1u, 42u, "OP456")

        assertTrue(frames.isEmpty())
    }

    @Test
    fun readRequestQueuesReadFrame() {
        val frames = mutableListOf<ByteArray>()
        val manager = RemoteIdManager(
            sendFrame = {
                frames += it.copyOf()
                true
            },
        )

        assertTrue(manager.requestRead())
        assertEquals(1, frames.size)
        assertEquals(RemoteIdProtocol.SUB_REMOTE_ID_READ, frames.single()[6].toInt() and 0xFF)
    }

    @Test
    fun staleReadRetryStopsAfterReadbackArrives() {
        val frames = mutableListOf<ByteArray>()
        val manager = RemoteIdManager(
            sendFrame = {
                frames += it.copyOf()
                true
            },
        )

        assertTrue(manager.requestRead())
        assertTrue(manager.requestReadIfStale("media_rx_ready", minIntervalMs = 0L))
        assertEquals(2, frames.size)
        assertEquals(RemoteIdProtocol.SUB_REMOTE_ID_READ, frames[0][6].toInt() and 0xFF)
        assertEquals(RemoteIdProtocol.SUB_REMOTE_ID_READ, frames[1][6].toInt() and 0xFF)

        manager.onRemoteIdConfig(
            RemoteIdConfigLite(
                entries = listOf(
                    RemoteIdEntryLite(
                        regionCode = "US",
                        registryId = "REG123",
                        operatorId = "",
                        selfId = "",
                        ridType = 2,
                    )
                )
            )
        )
        assertEquals(false, manager.requestReadIfStale("media_rx_ready", minIntervalMs = 0L))
        assertEquals(2, frames.size)
    }

    @Test
    fun pendingWriteFlushesWhenReadbackArrives() {
        val frames = mutableListOf<ByteArray>()
        val manager = RemoteIdManager(
            sendFrame = {
                frames += it.copyOf()
                true
            },
        )

        manager.onBasicId(1u, 236u, asciiBytes("SN789"), "SERIAL_NUMBER")
        assertTrue(frames.isEmpty())

        manager.onRemoteIdConfig(
            RemoteIdConfigLite(
                entries = listOf(
                    RemoteIdEntryLite(
                        regionCode = "US",
                        registryId = "REG123",
                        operatorId = "OP456",
                        selfId = "OLDSELF",
                        ridType = 2,
                    )
                )
            )
        )

        assertEquals(1, frames.size)
        assertTrue(frameJson(frames.single()).contains("\"registry_id\":\"REG123\""))
        assertTrue(frameJson(frames.single()).contains("\"self_id\":\"SN789\""))
        assertTrue(frameJson(frames.single()).contains("\"operator_id\":\"OP456\""))
    }

    private fun asciiBytes(text: String, size: Int = 20): List<UByte> {
        val bytes = ByteArray(size)
        text.toByteArray(StandardCharsets.US_ASCII).copyInto(bytes)
        return bytes.map { it.toUByte() }
    }

    private fun frameJson(frame: ByteArray): String =
        String(frame.copyOfRange(8, frame.size - 1), StandardCharsets.UTF_8)
}
