package com.connor.audiopreamp

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.os.Build

/**
 * One global-preamp engine: an AudioEffect attached to session 0 (the global
 * output mix), so its gain applies to ALL media audio.
 *
 * DynamicsProcessing is the effect designed for output-mix attach (API 28+,
 * present on most devices) — LoudnessEnhancer is only insertable on some
 * ROMs and is the fallback. Whichever ctor doesn't throw wins; construction
 * failure (e.g. "Cannot initialize effect engine … Error: -3") means this
 * host/uid/ROM combination can't insert that effect type.
 */
class PreampEngine private constructor(
    private val effect: AudioEffect,
    private val setGainDb: (Float) -> Unit,
    val describe: String,
) {
    fun setGain(gainDb: Float) = setGainDb(gainDb)
    fun release() {
        runCatching { effect.release() }
    }

    companion object {
        fun create(): PreampEngine {
            var first: Exception? = null
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    val dp = DynamicsProcessing(0 /* session 0 = output mix */)
                    dp.enabled = true
                    return PreampEngine(
                        dp,
                        { gain -> dp.setInputGainAllChannelsTo(gain) },
                        "DynamicsProcessing",
                    )
                } catch (e: Exception) {
                    first = e
                }
            }
            try {
                val le = LoudnessEnhancer(0)
                le.enabled = true
                return PreampEngine(
                    le,
                    { gain -> le.setTargetGain(Math.round(gain * 10)) },
                    "LoudnessEnhancer",
                )
            } catch (e: Exception) {
                if (first != null) e.addSuppressed(first)
                throw e
            }
        }
    }
}
