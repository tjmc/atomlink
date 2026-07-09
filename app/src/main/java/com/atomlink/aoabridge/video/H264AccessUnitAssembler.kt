package com.atomlink.aoabridge.video

/**
 * Groups Annex-B H.264 NAL units into access units (pictures).
 *
 * The raw H12 transport does not guarantee that one H12 frame equals one full
 * H.264 access unit. Some pictures may span multiple H12 frames/slices, so the
 * RTP path must assemble real AUs before packetization.
 */
class H264AccessUnitAssembler {

    private val pendingNals = mutableListOf<ByteArray>()
    private var pendingHasVcl = false
    private var pendingIsKeyFrame = false
    private var pendingPtsUs = 0L

    fun feed(annexB: ByteArray, ptsUs: Long): List<EncodedAccessUnit> {
        val complete = mutableListOf<EncodedAccessUnit>()
        val nals = splitNalUnitsWithStartCodes(annexB)
        for (nal in nals) {
            if (shouldStartNewAccessUnit(nal)) {
                buildPendingAccessUnit()?.let { complete += it }
            }
            if (pendingNals.isEmpty()) {
                pendingPtsUs = ptsUs
            }
            pendingNals += nal
            val nalType = h264NalType(nal)
            if (nalType == 1 || nalType == 5) {
                pendingHasVcl = true
                if (nalType == 5) {
                    pendingIsKeyFrame = true
                }
            }
        }
        return complete
    }

    fun reset() {
        pendingNals.clear()
        pendingHasVcl = false
        pendingIsKeyFrame = false
        pendingPtsUs = 0L
    }

    private fun shouldStartNewAccessUnit(nal: ByteArray): Boolean {
        if (pendingNals.isEmpty()) return false
        val nalType = h264NalType(nal)
        return when (nalType) {
            7, 8, 9 -> pendingHasVcl
            1, 5 -> pendingHasVcl && parseFirstMbInSlice(nal) == 0
            else -> false
        }
    }

    private fun buildPendingAccessUnit(): EncodedAccessUnit? {
        if (pendingNals.isEmpty()) return null
        val size = pendingNals.sumOf { it.size }
        val joined = ByteArray(size)
        var offset = 0
        for (nal in pendingNals) {
            System.arraycopy(nal, 0, joined, offset, nal.size)
            offset += nal.size
        }
        val au = EncodedAccessUnit(
            data = joined,
            isKeyFrame = pendingIsKeyFrame,
            ptsUs = pendingPtsUs,
        )
        pendingNals.clear()
        pendingHasVcl = false
        pendingIsKeyFrame = false
        pendingPtsUs = 0L
        return au
    }

    private fun splitNalUnitsWithStartCodes(data: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var current = findStartCode(data, 0) ?: return emptyList()
        while (true) {
            val next = findStartCode(data, current.first + current.second)
            val end = next?.first ?: data.size
            if (end > current.first) {
                result += data.copyOfRange(current.first, end)
            }
            if (next == null) break
            current = next
        }
        return result
    }

    private fun h264NalType(nalWithStartCode: ByteArray): Int {
        val sc = findStartCode(nalWithStartCode, 0) ?: return -1
        val nalOffset = sc.first + sc.second
        if (nalOffset >= nalWithStartCode.size) return -1
        return nalWithStartCode[nalOffset].toInt() and 0x1F
    }

    private fun parseFirstMbInSlice(nalWithStartCode: ByteArray): Int? {
        val sc = findStartCode(nalWithStartCode, 0) ?: return null
        val nalOffset = sc.first + sc.second
        if (nalOffset + 1 >= nalWithStartCode.size) return null
        val rbsp = unescapeRbsp(nalWithStartCode, nalOffset + 1)
        return BitReader(rbsp).readUnsignedExpGolomb()
    }

    private fun unescapeRbsp(data: ByteArray, offset: Int): ByteArray {
        val out = ArrayList<Byte>(data.size - offset)
        var zeroCount = 0
        for (i in offset until data.size) {
            val b = data[i]
            if (zeroCount == 2 && b.toInt() == 0x03) {
                zeroCount = 0
                continue
            }
            out += b
            zeroCount = if (b.toInt() == 0) zeroCount + 1 else 0
        }
        return ByteArray(out.size) { out[it] }
    }

    private fun findStartCode(data: ByteArray, offset: Int): Pair<Int, Int>? {
        for (i in offset until data.size - 2) {
            if ((data[i].toInt() and 0xFF) == 0x00 &&
                (data[i + 1].toInt() and 0xFF) == 0x00) {
                if (i + 3 < data.size && (data[i + 2].toInt() and 0xFF) == 0x00 &&
                    (data[i + 3].toInt() and 0xFF) == 0x01) {
                    return i to 4
                }
                if ((data[i + 2].toInt() and 0xFF) == 0x01) {
                    return i to 3
                }
            }
        }
        return null
    }

    private class BitReader(private val data: ByteArray) {
        private var bitOffset = 0

        fun readUnsignedExpGolomb(): Int? {
            var leadingZeroBits = 0
            while (true) {
                val bit = readBit() ?: return null
                if (bit == 1) break
                leadingZeroBits++
                if (leadingZeroBits > 31) return null
            }
            var suffix = 0
            repeat(leadingZeroBits) {
                suffix = (suffix shl 1) or (readBit() ?: return null)
            }
            return ((1 shl leadingZeroBits) - 1) + suffix
        }

        private fun readBit(): Int? {
            val byteIndex = bitOffset / 8
            if (byteIndex >= data.size) return null
            val bitIndex = 7 - (bitOffset % 8)
            bitOffset++
            return (data[byteIndex].toInt() shr bitIndex) and 1
        }
    }
}
