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

    /**
     * True while we have forced AAudio off mmap and still owe the previous
     * property values. Commit, not apply: a crash between setprop and this
     * write must not lose the value we have to restore.
     */
    val aaudioForced: Boolean
        get() = sp.getBoolean(KEY_AAUDIO_FORCED, false)

    val aaudioMmapPrev: String
        get() = sp.getString(KEY_AAUDIO_MMAP, "") ?: ""

    val aaudioExclPrev: String
        get() = sp.getString(KEY_AAUDIO_EXCL, "") ?: ""

    fun saveAaudioPrev(mmap: String, exclusive: String) {
        sp.edit()
            .putBoolean(KEY_AAUDIO_FORCED, true)
            .putString(KEY_AAUDIO_MMAP, mmap)
            .putString(KEY_AAUDIO_EXCL, exclusive)
            .commit()
    }

    fun clearAaudio() {
        sp.edit()
            .putBoolean(KEY_AAUDIO_FORCED, false)
            .remove(KEY_AAUDIO_MMAP)
            .remove(KEY_AAUDIO_EXCL)
            .commit()
    }

    companion object {
        const val KEY_GAIN = "gainDb"
        const val KEY_ENABLED = "enabled"
        const val KEY_AAUDIO_FORCED = "aaudioForced"
        const val KEY_AAUDIO_MMAP = "aaudioMmapPrev"
        const val KEY_AAUDIO_EXCL = "aaudioExclPrev"
    }
}
