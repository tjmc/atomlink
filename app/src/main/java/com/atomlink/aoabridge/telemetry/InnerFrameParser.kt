package com.atomlink.aoabridge.telemetry

import kotlin.math.abs

object InnerFrameParser {

    data class PartialTelemetryUpdate(
        val gps: GpsTelemetryLite? = null,
        val flightState: FlightStateLite? = null,
        val flightSettings: FlightSettingsLite? = null,
    )

    fun parse(outerType: Int, data: ByteArray, onUpdate: (PartialTelemetryUpdate) -> Unit) {
        var pos = 0
        while (pos <= data.size - 6) {
            if (data[pos].u8() == 0xFF && data[pos + 1].u8() == 0xFE) {
                val beLen = data.u16be(pos + 2)
                var frameTotal = 4 + beLen
                if (beLen < 3 || pos + frameTotal > data.size) {
                    val leLen = data.u16le(pos + 2)
                    val leTotal = 4 + leLen
                    if (leLen >= 3 && pos + leTotal <= data.size) {
                        frameTotal = leTotal
                    } else {
                        pos += 1
                        continue
                    }
                }

                val msgId = data.u16be(pos + 4)
                val payloadEnd = pos + frameTotal - 1
                if (payloadEnd < pos + 6) {
                    pos += 1
                    continue
                }
                val payload = data.copyOfRange(pos + 6, payloadEnd)
                routeFe(outerType, msgId, payload)?.let(onUpdate)
                pos += frameTotal
                continue
            }

            if (data[pos].u8() == 0xFF && data[pos + 1].u8() == 0xFD) {
                val kLen = data.u16le(pos + 2)
                val total = 4 + kLen
                if (kLen == 0 || pos + total > data.size) {
                    pos += 1
                    continue
                }

                val cmd = data.u16le(pos + 4)
                val payloadEnd = pos + total - 1
                if (payloadEnd < pos + 6) {
                    pos += 1
                    continue
                }
                val payload = data.copyOfRange(pos + 6, payloadEnd)
                routeSlink(outerType, cmd, payload)?.let(onUpdate)
                pos += total
                continue
            }

            pos += 1
        }
    }

    private fun routeFe(outerType: Int, msgId: Int, payload: ByteArray): PartialTelemetryUpdate? {
        return when {
            msgId == 0x0002 -> parseGps(payload)?.let { PartialTelemetryUpdate(gps = it) }
            msgId == 0x0202 -> parseFlightState(payload)?.let { PartialTelemetryUpdate(flightState = it) }
            outerType == 0x21 && (msgId == 0x020A || msgId == 0x0A02) -> parseFlightSettingsCv1(payload)
            else -> null
        }
    }

    private fun routeSlink(outerType: Int, cmd: Int, payload: ByteArray): PartialTelemetryUpdate? {
        return when (cmd) {
            0x0200 -> parseGps(payload)?.let { PartialTelemetryUpdate(gps = it) }
            0x0202 -> parseFlightState(payload)?.let { PartialTelemetryUpdate(flightState = it) }
            0x020A -> parseFlightSettingsCv1(payload)
            else -> null
        }
    }

    private fun parseFlightSettingsCv1(payload: ByteArray): PartialTelemetryUpdate? {
        if (payload.isEmpty()) {
            return null
        }
        val subType = payload[0].u8()
        if (subType !in 1..2 || payload.size < 18) {
            return null
        }
        val body = payload.copyOfRange(1, payload.size)
        return parseFlightSettings(body)?.let { PartialTelemetryUpdate(flightSettings = it) }
    }

    private fun parseGps(data: ByteArray): GpsTelemetryLite? {
        if (data.size < 13) {
            return null
        }
        val voltage = data.u16le(0) / 1000.0
        val remoteVoltage = data.u16le(2) / 100.0
        val longitudeDeg = data.i32le(4) / 1e7
        val latitudeDeg = data.i32le(8) / 1e7
        val satelliteCount = data[12].u8()
        val headingDeg = if (data.size > 14) data.u16le(13) / 100.0 else 0.0
        val heightFromHomeM = if (data.size > 20) kotlin.math.abs(data.i16le(19) / 10.0) else 0.0
        val horizSpeedMs = if (data.size > 22) data.u16le(21) / 10.0 else 0.0
        val vertSpeedMs = if (data.size > 24) data.i16le(23) / 10.0 else 0.0
        val batteryPct = if (data.size > 25) data[25].u8() else 0
        val altRaw = if (data.size > 51) data.i32le(48) else 0
        val altitudeM = when {
            altRaw == 0 -> 0.0
            abs(altRaw / 1000.0) > 2000.0 -> 0.0
            else -> altRaw / 1000.0
        }
        return GpsTelemetryLite(
            voltage = voltage,
            remoteVoltage = remoteVoltage,
            batteryPct = batteryPct,
            headingDeg = headingDeg,
            altitudeM = altitudeM,
            heightFromHomeM = heightFromHomeM,
            horizSpeedMs = horizSpeedMs,
            vertSpeedMs = vertSpeedMs,
            satelliteCount = satelliteCount,
            latitudeDeg = latitudeDeg,
            longitudeDeg = longitudeDeg,
        )
    }

    private fun parseFlightState(data: ByteArray): FlightStateLite? {
        if (data.size < 26) {
            return null
        }
        val b2 = data[2].u8()
        val speedIdx = b2 and 0x03
        val attIdx = (b2 shr 3) and 0x03
        val speedMode = when (speedIdx) {
            0 -> "low"
            1 -> "medium"
            2 -> "high"
            else -> "unknown"
        }
        val attitudeMode = when (attIdx) {
            0 -> "attitude"
            1 -> "optical"
            2 -> "gps"
            else -> "unknown"
        }
        return FlightStateLite(
            unlocked = data.bit(0, 0),
            flying = data.bit(0, 1),
            gpsDataReceived = data.bit(0, 2),
            rcConnected = data.bit(1, 3),
            indoor = !data.bit(7, 6),
            attitudeMode = attitudeMode,
            speedMode = speedMode,
        )
    }

    private fun parseFlightSettings(data: ByteArray): FlightSettingsLite? {
        if (data.size < 17) {
            return null
        }
        return FlightSettingsLite(
            limitHeightM = data.u16le(3),
            limitDistanceM = data.u16le(5),
            returnHeightM = data.u16le(7),
            beginnerMode = data[9].u8() != 0,
        )
    }

    private fun Byte.u8(): Int = toInt() and 0xFF

    private fun ByteArray.u16be(offset: Int): Int {
        if (offset + 1 >= size) return 0
        return (this[offset].u8() shl 8) or this[offset + 1].u8()
    }

    private fun ByteArray.u16le(offset: Int): Int {
        if (offset + 1 >= size) return 0
        return this[offset].u8() or (this[offset + 1].u8() shl 8)
    }

    private fun ByteArray.i16le(offset: Int): Int {
        if (offset + 1 >= size) return 0
        return (this[offset].u8() or (this[offset + 1].u8() shl 8)).toShort().toInt()
    }

    private fun ByteArray.i32le(offset: Int): Int {
        if (offset + 3 >= size) return 0
        return this[offset].u8() or
            (this[offset + 1].u8() shl 8) or
            (this[offset + 2].u8() shl 16) or
            (this[offset + 3].toInt() shl 24)
    }

    private fun ByteArray.bit(byteIndex: Int, bitIndex: Int): Boolean {
        if (byteIndex >= size) return false
        return ((this[byteIndex].u8() shr bitIndex) and 1) == 1
    }
}
