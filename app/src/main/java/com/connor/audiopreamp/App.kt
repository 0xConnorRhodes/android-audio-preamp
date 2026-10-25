package com.connor.audiopreamp

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        PreampForegroundService.createChannel(this)
        PreampController.init(this)

        // Last rites: if we crash while attenuating, pause media before the
        // process (and the effect) goes away. Covers exceptions; SIGKILL /
        // force-stop are covered by the Shizuku-side watchdog instead.
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                if (PreampController.safetyActive()) {
                    PreampController.pauseMediaNow(this, "crash")
                }
            }
            prev?.uncaughtException(t, e)
        }
    }
}
