package com.connor.audiopreamp

import android.content.Context

class PreampPrefs(context: Context) {
    private val sp = context.getSharedPreferences("preamp", Context.MODE_PRIVATE)

    /** Current preamp gain in dB (0 = bypass) — the slider value, applied
     *  to the effects as-is. No relabel migrations: the v16 attempt (stored
     *  value / 10) mangled the only scale that ever mattered (the DP path
     *  always applied the raw slider number as dB). Values written by v16
     *  builds are just numbers the user dialed; v17+ reads them as-is. */
    var gainDb: Float
        get() = sp.getFloat(KEY_GAIN, 0f)
        set(v) = sp.edit().putFloat(KEY_GAIN, v).apply()

    /** Whether the preamp should be active (FGS running, effect applied). */
    var enabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_ENABLED, v).apply()

    /** Whether the local logging code (Telemetry) may write its files.
     *  Default off. The toggle gates every file that code writes, the
     *  events file and the crash record alike; nothing is ever sent
     *  anywhere either way. Key literal must match
     *  Telemetry.KEY_LOGGING_ENABLED. */
    var loggingEnabled: Boolean
        get() = sp.getBoolean(KEY_LOGGING, false)
        set(v) = sp.edit().putBoolean(KEY_LOGGING, v).apply()

    companion object {
        const val KEY_GAIN = "gainDb"
        const val KEY_ENABLED = "enabled"
        const val KEY_LOGGING = "loggingEnabled"
    }
}
