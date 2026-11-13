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
 * The playback shape is intent-configurable (debug-only): MainActivity
 * forwards "tone_usage" / "tone_content" / "tone_perf" string extras so
 * scenarios can play a Google-reply-shaped track (e.g. usage assistant,
 * content speech, low-latency) and check whether the session-0 preamp
 * catches it. Changing extras while playing restarts the track.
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

    @Volatile var appContext: android.content.Context? = null

    @Volatile var selfSessionGainDb: Float? = null

    /** Playback shape, set from MainActivity intent extras (null = default
     *  media/music track). Applied on the next [start]. */
    @Volatile var usageName: String? = null
    @Volatile var contentName: String? = null
    @Volatile var perfName: String? = null

    /** "tts" = speak via the default TextToSpeech engine (Speech Services by
     *  Google — the same engine that voices the Google app's replies)
     *  instead of this process's AudioTrack. */
    @Volatile var srcName: String? = null

    /** Scratch-experiment lever: attach a LoudnessEnhancer at [catchGainDb]
     *  to this OTHER app's session id (per-session catcher mechanism probe). */
    @Volatile var catchSession: Int? = null
    @Volatile var catchGainDb: Float = -6f
    private var catchEffect: LoudnessEnhancer? = null

    const val SAMPLE_RATE = 44_100
    private const val FREQ_HZ = 440.0
    private const val AMPLITUDE = 22_000 // ~-3.5 dBFS
    private const val MAX_RUN_MS = 10 * 60 * 1000L

    /** Shorthand the app's own extras parse through. */
    fun configure(usage: String?, content: String?, perf: String?, src: String?) {
        usageName = usage
        contentName = content
        perfName = perf
        srcName = src
    }

    fun start() {
        if (track != null) {
            applySelfGain()
            return
        }
        if (srcName == "tts") {
            startTts()
            return
        }
        startInternal()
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
        tts?.let { runCatching { it.shutdown() } }
        tts = null
        runCatching { catchEffect?.release() }
        catchEffect = null
    }

    /** Attach a per-session LoudnessEnhancer to [sessionId] at [gainDb] —
     *  scratch probe for the session-catcher fix (cross-app session attach). */
    fun catchSessionEffect(sessionId: Int, gainDb: Float) {
        runCatching { catchEffect?.release() }
        catchEffect = null
        val e = LoudnessEnhancer(sessionId)
        e.setTargetGain(PreampMath.toMillibels(gainDb))
        e.enabled = true
        catchEffect = e
        android.util.Log.w("TestTone", "catcher on session $sessionId at $gainDb dB")
    }

    private var tts: android.speech.tts.TextToSpeech? = null

    /** Speak through the system TTS engine (Speech Services by Google on
     *  this fleet) — the reply-shaped playback this app's e2e scenarios
     *  need, triggerable purely from adb. */
    private fun startTts() {
        if (tts != null) return
        tts = android.speech.tts.TextToSpeech(appContext) { status ->
            if (status != android.speech.tts.TextToSpeech.SUCCESS) return@TextToSpeech
            repeat(3) {
                tts?.speak(
                    "The preamp test sentence number ${it + 1}, spoken by the text to speech engine.",
                    android.speech.tts.TextToSpeech.QUEUE_ADD,
                    null,
                    "preamp-tts-$it",
                )
            }
        }
    }

    private fun startInternal() = thread(name = "test-tone") {
        val attrs = AudioAttributes.Builder()
            .setUsage(usageFor(usageName))
            .setContentType(contentFor(contentName))
        if (perfName == "low_latency") {
            attrs.setFlags(attrs.build().flags or AudioAttributes.FLAG_LOW_LATENCY)
        }
        val buf = ShortArray(SAMPLE_RATE) { i ->
            (AMPLITUDE * kotlin.math.sin(2.0 * Math.PI * FREQ_HZ * i / SAMPLE_RATE)).toInt().toShort()
        }
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs.build())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(buf.size * 2)
            .setPerformanceMode(
                if (perfName == "low_latency") AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                else AudioTrack.PERFORMANCE_MODE_NONE
            )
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

    private fun usageFor(name: String?): Int = when (name) {
        "media" -> AudioAttributes.USAGE_MEDIA
        "assistant" -> AudioAttributes.USAGE_ASSISTANT
        "assistant_navigation" -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        "game" -> AudioAttributes.USAGE_GAME
        "alarm" -> AudioAttributes.USAGE_ALARM
        "unknown" -> AudioAttributes.USAGE_UNKNOWN
        else -> AudioAttributes.USAGE_MEDIA
    }

    private fun contentFor(name: String?): Int = when (name) {
        "music" -> AudioAttributes.CONTENT_TYPE_MUSIC
        "speech" -> AudioAttributes.CONTENT_TYPE_SPEECH
        "movie" -> AudioAttributes.CONTENT_TYPE_MOVIE
        "sonification" -> AudioAttributes.CONTENT_TYPE_SONIFICATION
        "unknown" -> AudioAttributes.CONTENT_TYPE_UNKNOWN
        else -> AudioAttributes.CONTENT_TYPE_MUSIC
    }
}
