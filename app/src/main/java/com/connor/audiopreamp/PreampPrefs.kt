package com.connor.audiopreamp

import android.content.Context

class PreampPrefs(context: Context) {
    private val sp = context.getSharedPreferences("preamp", Context.MODE_PRIVATE)

    init {
        // One-shot relabel for true-millibel gains (PreampMath.toMillibels):
        // divide the stored value by 10 so loudness is unchanged while the
        // number now reads true dB, interchangeable with the other apps.
        if (!sp.getBoolean(KEY_GAIN_MIGRATED, false)) {
            if (sp.contains(KEY_GAIN)) {
                val old = sp.getFloat(KEY_GAIN, 0f)
                sp.edit()
                    .putFloat(KEY_GAIN, (old / 10f).coerceIn(-50f, 15f))
                    .apply()
            }
            sp.edit().putBoolean(KEY_GAIN_MIGRATED, true).apply()
        }
    }

    /** Current preamp gain in dB (0 = bypass). */
    var gainDb: Float
        get() = sp.getFloat(KEY_GAIN, 0f)
        set(v) = sp.edit().putFloat(KEY_GAIN, v).apply()

    /** Whether the preamp should be active (FGS running, effect applied). */
    var enabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_ENABLED, v).apply()

    companion object {
        const val KEY_GAIN = "gainDb"
        const val KEY_ENABLED = "enabled"
        private const val KEY_GAIN_MIGRATED = "gainMigratedTrueDb"
    }
}
