package com.connor.audiopreamp

import android.content.Context
import android.media.AudioManager
import android.util.Log
import android.view.KeyEvent

/**
 * Safety: pause the active media session. Called before the preamp effect
 * disappears while attenuating — otherwise media that was intentionally
 * quietened jumps back to full volume.
 */
object MediaPause {
    private const val TAG = "PreampSafety"

    fun pause(context: Context, why: String) {
        Log.w(TAG, "pausing media ($why)")
        runCatching {
            val am = context.getSystemService(AudioManager::class.java) ?: return
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        }
    }
}
