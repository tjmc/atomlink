package com.atomlink.aoabridge.mavlink

import kotlin.math.abs

internal object GimbalPresetControl {
    // Mirrors Python MavlinkReceiver.GIMBAL_PRESET_MATCH_DEG
    private const val PRESET_MATCH_DEG = 3.0f

    // Mirrors Python _pick_direct_gimbal_preset()
    fun pickPreset(pitchDeg: Float?): Int? {
        if (pitchDeg == null || !pitchDeg.isFinite()) {
            return null
        }
        val presets = listOf(
            0.0f to 1,
            -90.0f to 2,
            -45.0f to 3,
        )
        var bestControl: Int? = null
        var bestError: Float? = null
        for ((target, control) in presets) {
            val error = abs(pitchDeg - target)
            if (error <= PRESET_MATCH_DEG && (bestError == null || error < bestError!!)) {
                bestError = error
                bestControl = control
            }
        }
        return bestControl
    }
}
