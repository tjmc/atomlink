package com.atomlink.aoabridge.video

/**
 * Patch an H.264 SPS NAL to add VUI `timing_info_present_flag=1` with a fixed
 * frame rate. This is required for downstream GStreamer pipelines (like
 * QGroundControl's `qgcqvideosink` running with `sync=TRUE` and
 * `max-lateness=5ms`) which need `h264parse` to output a real framerate on the
 * caps; without VUI timing, framerate becomes `0/1` and the sink drops frames
 * that appear "late" against a clock it can't reference, corrupting the
 * decoder's reference chain (visible as pixelize/smear until the next IDR).
 *
 * Android's `MediaCodec` H.264 encoder does not emit VUI timing on most
 * devices, and there is no `MediaFormat.KEY_*` to force it, so we patch the
 * SPS bytestream after the encoder produces it.
 *
 * Input format: SPS NAL bytes as produced by MediaCodec CSD extraction —
 * `[nal_header_byte, rbsp_bytes...]` with emulation-prevention bytes present.
 * Output format: same layout with VUI added; SDP `sprop-parameter-sets` and
 * every in-band SPS prepended to an IDR should carry the patched bytes.
 */
internal object H264SpsVuiPatcher {

    private const val NAL_TYPE_SPS = 7

    // Profiles that carry chroma/bit-depth/scaling fields before
    // log2_max_frame_num_minus4, per H.264 spec 7.3.2.1.1.
    private val HIGH_PROFILE_IDCS = intArrayOf(
        100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135,
    )

    /**
     * Return a new SPS NAL with VUI timing info added for [fps], or `null` if
     * patching is unnecessary (SPS already has a VUI section — we don't try to
     * splice inside an existing VUI) or unsafe (parse failure).
     */
    fun patchAddVuiTimingIfMissing(sps: ByteArray, fps: Int): ByteArray? {
        if (sps.isEmpty() || fps <= 0) return null
        val nalHeader = sps[0].toInt() and 0xFF
        if ((nalHeader and 0x1F) != NAL_TYPE_SPS) return null

        val rbspIn = deEmulate(sps, 1, sps.size)
        val reader = BitReader(rbspIn)
        val writer = BitWriter()

        try {
            // profile_idc, constraint_set flags + reserved, level_idc.
            val profileIdc = reader.readBits(8)
            writer.writeBits(profileIdc.toLong(), 8)
            val constraint = reader.readBits(8)
            writer.writeBits(constraint.toLong(), 8)
            val levelIdc = reader.readBits(8)
            writer.writeBits(levelIdc.toLong(), 8)

            // seq_parameter_set_id
            copyUe(reader, writer)

            if (profileIdc in HIGH_PROFILE_IDCS) {
                val chromaFormatIdc = copyUe(reader, writer)
                if (chromaFormatIdc == 3) {
                    writer.writeBit(reader.readBit()) // separate_colour_plane_flag
                }
                copyUe(reader, writer)             // bit_depth_luma_minus8
                copyUe(reader, writer)             // bit_depth_chroma_minus8
                writer.writeBit(reader.readBit()) // qpprime_y_zero_transform_bypass_flag
                val scalingMatrixPresent = reader.readBit()
                writer.writeBit(scalingMatrixPresent)
                if (scalingMatrixPresent == 1) {
                    val listCount = if (chromaFormatIdc == 3) 12 else 8
                    for (i in 0 until listCount) {
                        val listPresent = reader.readBit()
                        writer.writeBit(listPresent)
                        if (listPresent == 1) {
                            copyScalingList(reader, writer, if (i < 6) 16 else 64)
                        }
                    }
                }
            }

            // log2_max_frame_num_minus4
            copyUe(reader, writer)

            val picOrderCntType = copyUe(reader, writer)
            when (picOrderCntType) {
                0 -> copyUe(reader, writer) // log2_max_pic_order_cnt_lsb_minus4
                1 -> {
                    writer.writeBit(reader.readBit()) // delta_pic_order_always_zero_flag
                    copySe(reader, writer)            // offset_for_non_ref_pic
                    copySe(reader, writer)            // offset_for_top_to_bottom_field
                    val numRef = copyUe(reader, writer)
                    repeat(numRef) { copySe(reader, writer) }
                }
            }

            copyUe(reader, writer)             // max_num_ref_frames
            writer.writeBit(reader.readBit())  // gaps_in_frame_num_value_allowed_flag
            copyUe(reader, writer)             // pic_width_in_mbs_minus1
            copyUe(reader, writer)             // pic_height_in_map_units_minus1

            val frameMbsOnlyFlag = reader.readBit()
            writer.writeBit(frameMbsOnlyFlag)
            if (frameMbsOnlyFlag == 0) {
                writer.writeBit(reader.readBit()) // mb_adaptive_frame_field_flag
            }
            writer.writeBit(reader.readBit()) // direct_8x8_inference_flag

            val frameCroppingFlag = reader.readBit()
            writer.writeBit(frameCroppingFlag)
            if (frameCroppingFlag == 1) {
                copyUe(reader, writer)
                copyUe(reader, writer)
                copyUe(reader, writer)
                copyUe(reader, writer)
            }

            val vuiPresent = reader.readBit()
            writer.writeBit(1) // vui_parameters_present_flag
            if (vuiPresent == 1) {
                // Existing VUI is common on Android encoders, but it often
                // lacks timing_info. Preserve all existing VUI fields and add a
                // timing_info block only when timing_info_present_flag was 0.
                // If timing already exists, leave the SPS untouched.
                val patchedExistingVui = copyVuiAndAddTimingIfMissing(reader, writer, fps)
                if (!patchedExistingVui) return null
            } else {
                // Missing VUI: write a minimal VUI with timing info.
                writeMinimalVuiWithTiming(writer, fps)
            }

            // rbsp_trailing_bits: stop-bit 1 then zero-pad to byte alignment.
            writer.writeBit(1)
            writer.alignToByteWithZeros()

            val rbspOut = writer.toByteArray()
            val emu = emulate(rbspOut)
            val result = ByteArray(1 + emu.size)
            result[0] = sps[0]
            System.arraycopy(emu, 0, result, 1, emu.size)
            return result
        } catch (_: Exception) {
            return null
        }
    }

    // ── VUI helpers ──

    /**
     * Copy an existing VUI, inserting timing_info when it is absent. Returns
     * false when timing_info already exists and therefore no patch is needed.
     */
    private fun copyVuiAndAddTimingIfMissing(reader: BitReader, writer: BitWriter, fps: Int): Boolean {
        copyFlagThen(reader, writer) { // aspect_ratio_info_present_flag
            val aspectRatioIdc = reader.readBits(8)
            writer.writeBits(aspectRatioIdc.toLong(), 8)
            if (aspectRatioIdc == 255) { // Extended_SAR
                copyBits(reader, writer, 16) // sar_width
                copyBits(reader, writer, 16) // sar_height
            }
        }
        copyFlagThen(reader, writer) { // overscan_info_present_flag
            writer.writeBit(reader.readBit()) // overscan_appropriate_flag
        }
        copyFlagThen(reader, writer) { // video_signal_type_present_flag
            copyBits(reader, writer, 3) // video_format
            writer.writeBit(reader.readBit()) // video_full_range_flag
            copyFlagThen(reader, writer) { // colour_description_present_flag
                copyBits(reader, writer, 8) // colour_primaries
                copyBits(reader, writer, 8) // transfer_characteristics
                copyBits(reader, writer, 8) // matrix_coefficients
            }
        }
        copyFlagThen(reader, writer) { // chroma_loc_info_present_flag
            copyUe(reader, writer) // chroma_sample_loc_type_top_field
            copyUe(reader, writer) // chroma_sample_loc_type_bottom_field
        }

        val timingInfoPresent = reader.readBit()
        if (timingInfoPresent == 1) {
            return false
        }
        writeTimingInfo(writer, fps)

        val nalHrdPresent = reader.readBit()
        writer.writeBit(nalHrdPresent)
        if (nalHrdPresent == 1) copyHrdParameters(reader, writer)
        val vclHrdPresent = reader.readBit()
        writer.writeBit(vclHrdPresent)
        if (vclHrdPresent == 1) copyHrdParameters(reader, writer)
        if (nalHrdPresent == 1 || vclHrdPresent == 1) {
            writer.writeBit(reader.readBit()) // low_delay_hrd_flag
        }
        writer.writeBit(reader.readBit()) // pic_struct_present_flag
        copyFlagThen(reader, writer) { // bitstream_restriction_flag
            writer.writeBit(reader.readBit()) // motion_vectors_over_pic_boundaries_flag
            copyUe(reader, writer) // max_bytes_per_pic_denom
            copyUe(reader, writer) // max_bits_per_mb_denom
            copyUe(reader, writer) // log2_max_mv_length_horizontal
            copyUe(reader, writer) // log2_max_mv_length_vertical
            copyUe(reader, writer) // max_num_reorder_frames
            copyUe(reader, writer) // max_dec_frame_buffering
        }
        return true
    }

    private fun writeMinimalVuiWithTiming(writer: BitWriter, fps: Int) {
        writer.writeBit(0) // aspect_ratio_info_present_flag
        writer.writeBit(0) // overscan_info_present_flag
        writer.writeBit(0) // video_signal_type_present_flag
        writer.writeBit(0) // chroma_loc_info_present_flag
        writeTimingInfo(writer, fps)
        writer.writeBit(0) // nal_hrd_parameters_present_flag
        writer.writeBit(0) // vcl_hrd_parameters_present_flag
        writer.writeBit(0) // pic_struct_present_flag
        writer.writeBit(0) // bitstream_restriction_flag
    }

    private fun writeTimingInfo(writer: BitWriter, fps: Int) {
        writer.writeBit(1)                  // timing_info_present_flag
        writer.writeBits(1L, 32)           // num_units_in_tick
        writer.writeBits(2L * fps, 32)     // time_scale (2*fps ⇒ fps)
        writer.writeBit(1)                 // fixed_frame_rate_flag
    }

    private fun copyHrdParameters(reader: BitReader, writer: BitWriter) {
        val cpbCntMinus1 = copyUe(reader, writer)
        copyBits(reader, writer, 4) // bit_rate_scale
        copyBits(reader, writer, 4) // cpb_size_scale
        repeat(cpbCntMinus1 + 1) {
            copyUe(reader, writer) // bit_rate_value_minus1
            copyUe(reader, writer) // cpb_size_value_minus1
            writer.writeBit(reader.readBit()) // cbr_flag
        }
        copyBits(reader, writer, 5) // initial_cpb_removal_delay_length_minus1
        copyBits(reader, writer, 5) // cpb_removal_delay_length_minus1
        copyBits(reader, writer, 5) // dpb_output_delay_length_minus1
        copyBits(reader, writer, 5) // time_offset_length
    }

    private fun copyFlagThen(reader: BitReader, writer: BitWriter, block: () -> Unit) {
        val flag = reader.readBit()
        writer.writeBit(flag)
        if (flag == 1) block()
    }

    private fun copyBits(reader: BitReader, writer: BitWriter, n: Int) {
        require(n >= 0)
        var remaining = n
        while (remaining > 0) {
            val chunk = minOf(remaining, 31)
            writer.writeBits(reader.readBits(chunk).toLong(), chunk)
            remaining -= chunk
        }
    }

    // ── Exp-Golomb helpers ──

    private fun copyUe(reader: BitReader, writer: BitWriter): Int {
        var leadingZeros = 0
        while (true) {
            val b = reader.readBit()
            writer.writeBit(b)
            if (b == 1) break
            leadingZeros++
            if (leadingZeros > 31) throw IllegalStateException("ue too long")
        }
        var suffix = 0
        repeat(leadingZeros) {
            val b = reader.readBit()
            writer.writeBit(b)
            suffix = (suffix shl 1) or b
        }
        return ((1 shl leadingZeros) - 1) + suffix
    }

    private fun copySe(reader: BitReader, writer: BitWriter): Int {
        val ue = copyUe(reader, writer)
        return if (ue and 1 == 1) (ue + 1) ushr 1 else -((ue ushr 1))
    }

    private fun copyScalingList(reader: BitReader, writer: BitWriter, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (i in 0 until size) {
            if (nextScale != 0) {
                val deltaScale = copySe(reader, writer)
                nextScale = (lastScale + deltaScale + 256) and 0xFF
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    // ── Emulation prevention (Annex-B RBSP <-> EBSP) ──

    private fun deEmulate(src: ByteArray, from: Int, to: Int): ByteArray {
        val out = ArrayList<Byte>(to - from)
        var zeros = 0
        for (i in from until to) {
            val b = src[i].toInt() and 0xFF
            if (zeros >= 2 && b == 0x03) {
                zeros = 0
                continue
            }
            out.add(b.toByte())
            zeros = if (b == 0) zeros + 1 else 0
        }
        return ByteArray(out.size) { out[it] }
    }

    private fun emulate(rbsp: ByteArray): ByteArray {
        val out = ArrayList<Byte>(rbsp.size + rbsp.size / 8 + 4)
        var zeros = 0
        for (b in rbsp) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && (v and 0xFC) == 0) {
                out.add(0x03)
                zeros = 0
            }
            out.add(v.toByte())
            zeros = if (v == 0) zeros + 1 else 0
        }
        return ByteArray(out.size) { out[it] }
    }

    // ── Bit I/O ──

    internal class BitReader(private val data: ByteArray) {
        private var bitIndex = 0

        fun readBit(): Int {
            val byteIndex = bitIndex ushr 3
            if (byteIndex >= data.size) throw IllegalStateException("EOF in SPS")
            val shift = 7 - (bitIndex and 7)
            bitIndex++
            return (data[byteIndex].toInt() ushr shift) and 1
        }

        fun readBits(n: Int): Int {
            require(n in 0..31)
            var v = 0
            repeat(n) { v = (v shl 1) or readBit() }
            return v
        }
    }

    internal class BitWriter {
        private val bytes = java.io.ByteArrayOutputStream()
        private var current = 0
        private var bitsFilled = 0

        fun writeBit(bit: Int) {
            current = (current shl 1) or (bit and 1)
            bitsFilled++
            if (bitsFilled == 8) {
                bytes.write(current)
                current = 0
                bitsFilled = 0
            }
        }

        fun writeBits(value: Long, n: Int) {
            require(n in 0..32)
            for (i in n - 1 downTo 0) {
                writeBit(((value ushr i) and 1L).toInt())
            }
        }

        fun alignToByteWithZeros() {
            while (bitsFilled != 0) writeBit(0)
        }

        fun toByteArray(): ByteArray {
            if (bitsFilled != 0) alignToByteWithZeros()
            return bytes.toByteArray()
        }
    }
}
