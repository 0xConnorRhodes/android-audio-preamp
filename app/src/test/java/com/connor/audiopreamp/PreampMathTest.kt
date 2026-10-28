package com.connor.audiopreamp

import org.junit.Assert.assertEquals
import org.junit.Test

class PreampMathTest {

    @Test
    fun convertsDbToMillibels() {
        assertEquals(0, PreampMath.toMillibels(0f))
        assertEquals(3500, PreampMath.toMillibels(3.5f))
        assertEquals(-24500, PreampMath.toMillibels(-24.5f))
        assertEquals(15000, PreampMath.toMillibels(15f))
    }

    @Test
    fun millibelsAreTrueDb_notTheOld10xScale() {
        // Regression pins for the v16 bug: the controller divided these
        // millibels by 10 to "recover dB", so DynamicsProcessing received
        // slider * 100 dB (-0.5 slider → -50 dB, barely audible; -2 →
        // silence). These values feed ONLY the LoudnessEnhancer path now.
        assertEquals(-500, PreampMath.toMillibels(-0.5f))
        assertEquals(-2000, PreampMath.toMillibels(-2f))
        assertEquals(-20000, PreampMath.toMillibels(-20f))
    }

    @Test
    fun clampsToSliderRange() {
        assertEquals(PreampMath.MIN_DB, PreampMath.clampDb(-99f), 0f)
        assertEquals(PreampMath.MAX_DB, PreampMath.clampDb(99f), 0f)
        assertEquals(3.5f, PreampMath.clampDb(3.5f), 0f)
    }

    @Test
    fun formatsDb() {
        assertEquals("0.0 dB", PreampMath.formatDb(0f))
        assertEquals("+3.5 dB", PreampMath.formatDb(3.5f))
        assertEquals("-12.0 dB", PreampMath.formatDb(-12f))
        assertEquals("-4.5 dB", PreampMath.formatDb(-4.5f))
    }

    @Test
    fun stepsCoversHalfDbIncrements() {
        // -50..+15 = 65 dB / 0.5 = 130 intervals = 129 steps.
        assertEquals(129, PreampMath.steps())
    }
}
