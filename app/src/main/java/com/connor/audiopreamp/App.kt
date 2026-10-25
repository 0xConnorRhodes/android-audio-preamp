package com.connor.audiopreamp

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        PreampForegroundService.createChannel(this)
        PreampController.init(this)
    }
}
