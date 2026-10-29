package com.connor.audiopreamp

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.concurrent.thread

/**
 * E2E helper: a sine tone on the normal media path (AudioTrack ->
 * AudioFlinger -> session-0 effect chain), so scenarios can measure
 * preamp attenuation via the mixer's signal-power history. Started from
 * MainActivity's "play_test_tone" intent extra, stopped by
 * "stop_test_tone" (or a hard [MAX_RUN_MS] cap).
 *
 * Debug-only surface, same spirit as safety_test_pause. Not used by any
 * production code path.
 */
object TestTone {
    @Volatile private var track: AudioTrack? = null

    const val SAMPLE_RATE = 44_100
    private const val FREQ_HZ = 440.0
    private const val AMPLITUDE = 22_000 // ~-3.5 dBFS
    private const val MAX_RUN_MS = 10 * 60 * 1000L

    fun start() {
        if (track != null) return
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

    fun stop() {
        track = null
    }
}
