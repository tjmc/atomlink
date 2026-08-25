package com.atomlink.aoabridge.video

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class H264SpsVuiPatcherTest {

    @Test
    fun patchesSpsWithMissingVui() {
        val sps = baselineSps(vui = null)
        val patched = H264SpsVuiPatcher.patchAddVuiTimingIfMissing(sps, 24)
        assertNotNull("missing VUI should be patched", patched)
        assertNull("patched SPS should already have timing", H264SpsVuiPatcher.patchAddVuiTimingIfMissing(patched!!, 24))
    }

    @Test
    fun patchesExistingVuiWhenTimingIsMissing() {
        val sps = baselineSps(vui = Vui(timingPresent = false))
        val patched = H264SpsVuiPatcher.patchAddVuiTimingIfMissing(sps, 24)
        assertNotNull("existing VUI without timing should be patched", patched)
        assertNull("patched SPS should already have timing", H264SpsVuiPatcher.patchAddVuiTimingIfMissing(patched!!, 24))
    }

    @Test
    fun leavesExistingTimingUntouched() {
        val sps = baselineSps(vui = Vui(timingPresent = true))
        assertNull("existing VUI timing should not be rewritten", H264SpsVuiPatcher.patchAddVuiTimingIfMissing(sps, 24))
    }

    private data class Vui(val timingPresent: Boolean)

    private fun baselineSps(vui: Vui?): ByteArray {
        val w = H264SpsVuiPatcher.BitWriter()
        w.writeBits(66, 8)  // profile_idc = Baseline
        w.writeBits(0, 8)   // constraint flags + reserved
        w.writeBits(40, 8)  // level_idc = 4.0
        writeUe(w, 0)       // seq_parameter_set_id
        writeUe(w, 0)       // log2_max_frame_num_minus4
        writeUe(w, 0)       // pic_order_cnt_type
        writeUe(w, 0)       // log2_max_pic_order_cnt_lsb_minus4
        writeUe(w, 1)       // max_num_ref_frames
        w.writeBit(0)       // gaps_in_frame_num_value_allowed_flag
        writeUe(w, 119)     // pic_width_in_mbs_minus1 (1920)
        writeUe(w, 67)      // pic_height_in_map_units_minus1 (1088)
        w.writeBit(1)       // frame_mbs_only_flag
        w.writeBit(1)       // direct_8x8_inference_flag
        w.writeBit(1)       // frame_cropping_flag
        writeUe(w, 0)       // frame_crop_left_offset
        writeUe(w, 0)       // frame_crop_right_offset
        writeUe(w, 0)       // frame_crop_top_offset
        writeUe(w, 4)       // frame_crop_bottom_offset (1088 -> 1080)
        if (vui == null) {
            w.writeBit(0)   // vui_parameters_present_flag
        } else {
            w.writeBit(1)   // vui_parameters_present_flag
            w.writeBit(0)   // aspect_ratio_info_present_flag
            w.writeBit(0)   // overscan_info_present_flag
            w.writeBit(1)   // video_signal_type_present_flag
            w.writeBits(5, 3) // video_format = unspecified
            w.writeBit(0)   // video_full_range_flag
            w.writeBit(1)   // colour_description_present_flag
            w.writeBits(1, 8) // colour_primaries = BT.709
            w.writeBits(1, 8) // transfer_characteristics = BT.709
            w.writeBits(1, 8) // matrix_coefficients = BT.709
            w.writeBit(0)   // chroma_loc_info_present_flag
            if (vui.timingPresent) {
                w.writeBit(1)       // timing_info_present_flag
                w.writeBits(1, 32)  // num_units_in_tick
                w.writeBits(48, 32) // time_scale
                w.writeBit(1)       // fixed_frame_rate_flag
            } else {
                w.writeBit(0)       // timing_info_present_flag
            }
            w.writeBit(0)   // nal_hrd_parameters_present_flag
            w.writeBit(0)   // vcl_hrd_parameters_present_flag
            w.writeBit(0)   // pic_struct_present_flag
            w.writeBit(0)   // bitstream_restriction_flag
        }
        w.writeBit(1)       // rbsp_stop_one_bit
        w.alignToByteWithZeros()
        return byteArrayOf(0x67) + w.toByteArray()
    }

    private fun writeUe(w: H264SpsVuiPatcher.BitWriter, value: Int) {
        val codeNum = value + 1
        val bits = 32 - Integer.numberOfLeadingZeros(codeNum)
        repeat(bits - 1) { w.writeBit(0) }
        w.writeBits(codeNum.toLong(), bits)
    }
}
