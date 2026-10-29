package com.connor.audiopreamp

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import kotlin.concurrent.thread

/**
 * E2E helper: a sine tone on the normal media path (AudioTrack ->
 * AudioFlinger -> session-0 effect chain), so scenarios can measure
 * preamp attenuation via the mixer's signal-power history. Started from
 * MainActivity's "play_test_tone" intent extra, stopped by
 * "stop_test_tone" (or a hard [MAX_RUN_MS] cap).
 *
 * [selfSessionGainDb] (extra "self_tone_gain_db") attaches a
 * LoudnessEnhancer to the tone's OWN session, converted through
 * [PreampMath.toMillibels] — the exact conversion the fleet's preamps
 * use. Reason: the AVD's session-0 effect chains attach and report
 * enabled while processing nothing audible (DP AND LE both), so
 * perceived-volume numbers on an emulator come from the per-session
 * path. Real devices' session-0 DP honors input gain (phone-confirmed).
 *
 * Debug-only surface, same spirit as safety_test_pause. Not used by any
 * production code path.
 */
object TestTone {
    @Volatile private var track: AudioTrack? = null
    private var selfEnhancer: LoudnessEnhancer? = null

    @Volatile var selfSessionGainDb: Float? = null

    const val SAMPLE_RATE = 44_100
    private const val FREQ_HZ = 440.0
    private const val AMPLITUDE = 22_000 // ~-3.5 dBFS
    private const val MAX_RUN_MS = 10 * 60 * 1000L

    fun start() {
        if (track != null) {
            applySelfGain()
            return
        }
        thread(name = "test-tone") {
            val buf = ShortArray(SAMPLE_RATE) { i ->
                (AMPLITUDE * kotlin.math.sin(2.0 * Math.PI * FREQ_HZ * i / SAMPLE_RATE)).toInt().toShort()
            }
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(buf.size * 2)
                .build()
            track = t
            applySelfGain()
            t.play()
            val deadline = System.currentTimeMillis() + MAX_RUN_MS
            while (track === t && System.currentTimeMillis() < deadline) {
                t.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
            }
            runCatching { t.stop() }
            runCatching { t.release() }
            if (track === t) track = null
        }
    }

    /** Create-or-update the self-session enhancer to [selfSessionGainDb].
     *  Live-adjustable: setTargetGain applies without restarting the tone,
     *  so e2e power dumps see clean per-gain regimes. */
    private fun applySelfGain() {
        val db = selfSessionGainDb
        if (db == null) {
            runCatching { selfEnhancer?.release() }
            selfEnhancer = null
            return
        }
        val t = track ?: return
        val e = selfEnhancer ?: runCatching {
            LoudnessEnhancer(t.audioSessionId).also { selfEnhancer = it }
        }.getOrNull() ?: return
        runCatching {
            e.setTargetGain(PreampMath.toMillibels(db))
            e.enabled = true
        }
    }

    fun stop() {
        track = null
        runCatching { selfEnhancer?.release() }
        selfEnhancer = null
    }
}
