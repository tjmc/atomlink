package com.atomlink.aoabridge.mavlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GimbalPresetControlTest {
    @Test
    fun pickPresetMatchesPythonThresholds() {
        assertEquals(1, GimbalPresetControl.pickPreset(0.0f))
        assertEquals(1, GimbalPresetControl.pickPreset(2.9f))
        assertEquals(2, GimbalPresetControl.pickPreset(-90.0f))
        assertEquals(2, GimbalPresetControl.pickPreset(-87.1f))
        assertEquals(3, GimbalPresetControl.pickPreset(-45.0f))
        assertEquals(3, GimbalPresetControl.pickPreset(-47.9f))
    }

    @Test
    fun pickPresetReturnsNullOutsideToleranceOrForNonFiniteInput() {
        assertNull(GimbalPresetControl.pickPreset(4.0f))
        assertNull(GimbalPresetControl.pickPreset(-50.5f))
        assertNull(GimbalPresetControl.pickPreset(Float.NaN))
        assertNull(GimbalPresetControl.pickPreset(Float.POSITIVE_INFINITY))
        assertNull(GimbalPresetControl.pickPreset(null))
    }
}
