package com.connor.audiopreamp

import java.util.Locale

/** Pure helpers around the dB value — unit-tested. */
object PreampMath {
    const val MIN_DB = -50f
    const val MAX_DB = 15f

    /** Slider step in dB. */
    const val STEP_DB = 0.5f

    fun clampDb(db: Float): Float = db.coerceIn(MIN_DB, MAX_DB)

    /** LoudnessEnhancer.setTargetGain takes millibels. True conversion:
     *  a dB here is now the same dB as in the audiobook player and
     *  podcasts2 (all three used to disagree by 10-100x). Stored prefs are
     *  divided by 10 once in [PreampPrefs] so loudness is unchanged. */
    fun toMillibels(db: Float): Int = Math.round(db * 1000f)

    fun formatDb(db: Float): String =
        if (db == 0f) "0.0 dB" else String.format(Locale.US, "%+.1f dB", db)

    /** Number of Slider steps: gaps between discrete 0.5 dB values. */
    fun steps(): Int = (((MAX_DB - MIN_DB) / STEP_DB).toInt() - 1)
}
