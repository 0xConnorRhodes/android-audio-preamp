package com.connor.audiopreamp

import android.app.Application
import com.connor.audiopreamp.telemetry.Telemetry

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Telemetry.init(this)
        Telemetry.flushPendingCrash()
        PreampForegroundService.createChannel(this)
        PreampController.init(this)

        // Route snapshot on every open — the "works with earbuds, dead with
        // the Sony XM3" class of bug leaves the routing evidence here.
        Telemetry.event("app_open", AudioRoutes.snapshot(this))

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
            runCatching { Telemetry.reportCrash(t, e) }
            prev?.uncaughtException(t, e)
        }
    }
}
