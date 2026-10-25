package com.connor.audiopreamp

import android.media.audiofx.LoudnessEnhancer

/**
 * Runs inside a Shizuku-spawned process (shell or root uid). Only privileged
 * uids may attach an effect to the global output mix (audio session 0), so
 * the LoudnessEnhancer created here adjusts ALL media audio mixed by the
 * output thread — every app, not just this one. Same trick as the volume
 * slider inside the audiobook player, but global.
 *
 * Keep this class simple: Shizuku instantiates it directly and calls it over
 * binder — no framework types in fields, no Android UI imports.
 */
class PreampUserService : IPreampService.Stub() {

    private var enhancer: LoudnessEnhancer? = null
    private var lastError: String? = null
    private var gainMb: Int = 0

    override fun setGain(gainMb: Int) {
        this.gainMb = gainMb
        try {
            if (enhancer == null) {
                // ctor arg is the audio session: 0 = global output mix
                enhancer = LoudnessEnhancer(0).also { it.enabled = true }
            }
            enhancer!!.setTargetGain(gainMb)
            lastError = null
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            releaseQuietly()
        }
    }

    override fun clear() {
        releaseQuietly()
        lastError = null
    }

    override fun status(): String {
        val e = enhancer
        return when {
            lastError != null -> "error: $lastError"
            e != null -> "active ${gainMb / 10f} dB"
            else -> "idle"
        }
    }

    private fun releaseQuietly() {
        runCatching { enhancer?.release() }
        enhancer = null
    }
}
