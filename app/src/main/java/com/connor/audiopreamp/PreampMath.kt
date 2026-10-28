package com.connor.audiopreamp

import java.util.Locale

/** Pure helpers around the dB value — unit-tested. */
object PreampMath {
    const val MIN_DB = -50f
    const val MAX_DB = 15f

    /** Slider step in dB. */
    const val STEP_DB = 0.5f

    fun clampDb(db: Float): Float = db.coerceIn(MIN_DB, MAX_DB)

    /** LoudnessEnhancer.setTargetGain takes millibels. This conversion is
     *  for THAT PATH ONLY (PreampEngine's LE fallback). DynamicsProcessing
     *  input gain takes dB directly — never feed toMillibels() output into
     *  setInputGainAllChannelsTo or the AIDL setGain: doing exactly that in
     *  v16 attenuated by 100x (slider -0.5 → -50 dB, -2 → silence).
     *  The rest of the fleet (podcasts2, audiobook_player, movie_player)
     *  uses this same true-dB convention: 1 slider unit = 1 dB. */
    fun toMillibels(db: Float): Int = Math.round(db * 1000f)

    fun formatDb(db: Float): String =
        if (db == 0f) "0.0 dB" else String.format(Locale.US, "%+.1f dB", db)

    /** Number of Slider steps: gaps between discrete 0.5 dB values. */
    fun steps(): Int = (((MAX_DB - MIN_DB) / STEP_DB).toInt() - 1)
}
