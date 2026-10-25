package com.connor.audiopreamp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Re-activates the preamp after reboot or app update if it was enabled. */
class PreampBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        if (!PreampPrefs(context).enabled) return
        PreampForegroundService.createChannel(context)
        PreampForegroundService.start(context)
    }
}
