package com.connor.audiopreamp

import android.app.Activity
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * NOT user-facing. Lives in the separate ":testsession" process so the e2e
 * safety scenario can hold a real, ACTIVE media session that survives the
 * main process being killed — the only way to prove on an emulator that a
 * pause (watchdog shell keyevent / in-app dispatch) actually reaches a
 * playing session.
 *
 * It plays a real looping tone: media-key routing on modern Android follows
 * ACTUAL playback (AudioPlaybackConfiguration), so a fake PLAYING state
 * never receives key events.
 *
 * Exported for adb-am starts (explicit component only, no intent filter).
 * Screen text: "session-state: playing|paused".
 */
class TestSessionActivity : Activity() {

    private var session: MediaSession? = null
    private var player: MediaPlayer? = null
    private lateinit var text: TextView
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Follow the system theme: dark palette in night mode, light otherwise.
        val dark = isDarkUiMode(resources.configuration.uiMode)
        val bg = if (dark) 0xFF101820.toInt() else 0xFFFFFFFF.toInt()
        val fgTitle = if (dark) 0xFFE0E0E0.toInt() else 0xFF444444.toInt()
        val fgText = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val title = TextView(this).apply {
            text = "Preamp safety test session (real looping tone)"
            textSize = 20f
            setTextColor(fgTitle)
            setPadding(48, 200, 48, 16)
        }
        text = TextView(this).apply {
            text = "session-state: playing"
            textSize = 32f
            setTextColor(fgText)
            setPadding(48, 48, 48, 48)
        }
        setContentView(
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setBackgroundColor(bg)
                addView(title)
                addView(text)
            }
        )

        player = MediaPlayer().apply {
            setDataSource(toneFile().absolutePath)
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            isLooping = true
            prepare()
            start()
        }

        val ms = MediaSession(this, "preamp-safety-test")
        ms.setCallback(
            object : MediaSession.Callback() {
                override fun onPause() {
                    main.post { text.text = "session-state: paused" }
                }

                override fun onPlay() {
                    main.post { text.text = "session-state: playing" }
                }
            },
            main,
        )
        ms.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .build()
        )
        ms.isActive = true
        session = ms
    }

    override fun onDestroy() {
        runCatching { player?.release() }
        player = null
        session?.release()
        session = null
        super.onDestroy()
    }

    /** 1 kHz sine, 1 s, mono 16-bit 44.1 kHz PCM WAV. */
    private fun toneFile(): File {
        val f = File(cacheDir, "tone.wav")
        if (!f.isFile) {
            val rate = 44_100
            val samples = ShortArray(rate) {
                (sin(2 * PI * 1000.0 * it / rate) * 20_000).toInt().toShort() // quiet
            }
            val data = samples.size * 2
            val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()); header.putInt(36 + data)
            header.put("WAVE".toByteArray()); header.put("fmt ".toByteArray())
            header.putInt(16); header.putShort(1); header.putShort(1)
            header.putInt(rate); header.putInt(rate * 2); header.putShort(2); header.putShort(16)
            header.put("data".toByteArray()); header.putInt(data)
            f.outputStream().use { out ->
                out.write(header.array())
                val pcm = java.nio.ByteBuffer.allocate(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (s in samples) pcm.putShort(s)
                out.write(pcm.array())
            }
        }
        return f
    }
}
