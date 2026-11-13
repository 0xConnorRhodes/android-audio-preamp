package com.connor.audiopreamp

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Engine seam so concurrency tests can run without real AudioEffects.
 */
interface PreampEffect {
    val describe: String
    fun setGain(gainDb: Float)
    fun health(): Map<String, Any?>
    fun applied(wantedDb: Float): Boolean
    fun release()
}

/**
 * One global-preamp engine: an AudioEffect attached to session 0 (the global
 * output mix), so its gain applies to ALL media audio.
 *
 * E2E lever: [forceLoudnessEnhancer] skips the DynamicsProcessing attempt —
 * the AOSP (emulator) DP implementation accepts setInputGainAllChannelsTo and
 * reports it back via getInputGainByChannelIndex while processing nothing, so
 * volume measurements on an AVD need the LoudnessEnhancer fallback. Real
 * devices' vendor DP honors input gain (phone-confirmed). Set from
 * MainActivity's "force_le" intent extra.
 *
 * DynamicsProcessing is the effect designed for output-mix attach (API 28+,
 * present on most devices) — LoudnessEnhancer is only insertable on some
 * ROMs and is the fallback. Whichever ctor doesn't throw wins; construction
 * failure (e.g. "Cannot initialize effect engine … Error: -3") means this
 * host/uid/ROM combination can't insert that effect type.
 *
 * Construction success does NOT guarantee the gain reaches the audio path:
 * the framework can later disable the effect or yank control (route changes
 * move output threads), silently. [health] reads back the framework-side
 * truth so the controller (and telemetry) can notice and re-arm.
 */
class PreampEngine private constructor(
    private val effect: AudioEffect,
    private val setGainDb: (Float) -> Unit,
    private val readGainDb: (() -> Float?)?,
    override val describe: String,
) : PreampEffect {

    private val released = AtomicBoolean(false)

    init {
        LIVE.incrementAndGet()
    }

    /**
     * Framework-side truth. `enabled` = the effect chain is active;
     * `hasControl` = this instance owns the parameters (another client may
     * have stolen priority); `gain_db` = actual applied input gain.
     */
    override fun health(): Map<String, Any?> = runCatching {
        mapOf(
            "engine" to describe,
            "enabled" to effect.enabled,
            "hasControl" to effect.hasControl(),
            "gain_db" to readGainDb?.invoke(),
        )
    }.getOrElse {
        mapOf("engine" to describe, "health_error" to (it.message ?: it.javaClass.simpleName))
    }

    /** True when the engine is enabled, in control, and at [wantedDb]. */
    override fun applied(wantedDb: Float): Boolean {
        val h = health()
        if (h["enabled"] != true || h["hasControl"] != true) return false
        val g = h["gain_db"] as? Float ?: return false
        return kotlin.math.abs(g - wantedDb) < 0.05f
    }

    override fun setGain(gainDb: Float) = setGainDb(gainDb)
    override fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { effect.release() }
        LIVE.decrementAndGet()
    }

    companion object {
        @Volatile var forceLoudnessEnhancer: Boolean = false

        /** Engines constructed but not yet released, in THIS process. More
         *  than one while a host is active means an engine leaked — exactly
         *  the "BT switch → silence" bug (two -22 dB effects in series).
         *  Reported with every rearm/apply telemetry event. */
        private val LIVE = AtomicInteger()
        val liveCount: Int get() = LIVE.get()

        fun create(sessionId: Int = 0): PreampEngine {
            var first: Exception? = null
            if (Build.VERSION.SDK_INT >= 28 && !forceLoudnessEnhancer) {
                try {
                    val dp = DynamicsProcessing(sessionId)
                    dp.enabled = true
                    return PreampEngine(
                        dp,
                        { gain -> dp.setInputGainAllChannelsTo(gain) },
                        { runCatching { dp.getInputGainByChannelIndex(0) }.getOrNull() },
                        if (sessionId == 0) "DynamicsProcessing" else "DynamicsProcessing@$sessionId",
                    )
                } catch (e: Exception) {
                    first = e
                }
            }
            try {
                val le = LoudnessEnhancer(sessionId)
                le.enabled = true
                return PreampEngine(
                    le,
                    { gain -> le.setTargetGain(PreampMath.toMillibels(gain)) },
                    { le.targetGain / 1000f },
                    if (sessionId == 0) "LoudnessEnhancer" else "LoudnessEnhancer@$sessionId",
                )
            } catch (e: Exception) {
                if (first != null) e.addSuppressed(first)
                throw e
            }
        }

        /**
         * Replace [old] with a fresh effect attached to the CURRENT active
         * output thread (route changes can strand the old one on a dead
         * thread). The replacement is fully constructed, enabled and gain-set
         * BEFORE the old one is released: a brief double-attenuation is the
         * safe failure direction, a gap back to 0 dB would be a loud spike.
         * Throws (and keeps [old] alive) if the fresh attach fails.
         */
        fun swapIn(old: PreampEngine?, gainDb: Float): PreampEngine {
            val fresh = create()
            fresh.setGain(gainDb)
            old?.release()
            return fresh
        }
    }
}
