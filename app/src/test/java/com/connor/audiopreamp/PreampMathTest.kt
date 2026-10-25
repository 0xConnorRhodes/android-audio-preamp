package com.connor.audiopreamp

import org.junit.Assert.assertEquals
import org.junit.Test

class PreampMathTest {

    @Test
    fun convertsDbToMillibels() {
        assertEquals(0, PreampMath.toMillibels(0f))
        assertEquals(35, PreampMath.toMillibels(3.5f))
        assertEquals(-245, PreampMath.toMillibels(-24.5f))
        assertEquals(150, PreampMath.toMillibels(15f))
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
        // -24..+15 = 39 dB / 0.5 = 78 intervals = 77 steps.
        assertEquals(77, PreampMath.steps())
    }
}
