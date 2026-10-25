package com.connor.audiopreamp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps our process alive so the binder to the Shizuku-side
 * [PreampUserService] (which owns the effect) is never dropped. Without
 * this, a cached app process dies under memory pressure and Shizuku tears
 * the user service — and the preamp — down.
 */
class PreampForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                // Safety: pause media BEFORE the effect goes away — the user
                // was listening at attenuated volume.
                if (PreampPrefs(this).gainDb < 0f) {
                    PreampController.pauseMediaNow(this, "disabled")
                }
                PreampPrefs(this).enabled = false
                PreampController.deactivate()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                START_NOT_STICKY
            }
            else -> {
                val prefs = PreampPrefs(this)
                prefs.enabled = true
                val gainDb = PreampMath.clampDb(prefs.gainDb)
                goForeground(gainDb)
                PreampController.activate(
                    PreampMath.toMillibels(gainDb),
                    intent?.getBooleanExtra(EXTRA_FORCE_SHIZUKU, false) == true,
                )
                START_STICKY
            }
        }
    }

    override fun onDestroy() {
        // System-initiated stop while still enabled (the user-stop path
        // above clears `enabled` first, so no double pause).
        val prefs = PreampPrefs(this)
        if (prefs.enabled && prefs.gainDb < 0f) {
            PreampController.pauseMediaNow(this, "service destroyed")
        }
        // START_STICKY (system kill) brings us back to re-apply the gain.
        PreampController.deactivate()
        super.onDestroy()
    }

    private fun goForeground(gainDb: Float) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notification(this, gainDb),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIF_ID, notification(this, gainDb))
        }
    }

    companion object {
        private const val CHANNEL_ID = "preamp"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "com.connor.audiopreamp.STOP"
        const val EXTRA_FORCE_SHIZUKU = "force_shizuku"

        fun start(context: Context, forceShizuku: Boolean = false) {
            context.startForegroundService(
                Intent(context, PreampForegroundService::class.java)
                    .putExtra(EXTRA_FORCE_SHIZUKU, forceShizuku)
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, PreampForegroundService::class.java)
                    .setAction(ACTION_STOP)
            )
        }

        fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Preamp", NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Global audio preamp is active"
                    setShowBadge(false)
                }
            )
        }

        /** Refresh the FGS notification after a slider change (active only). */
        fun updateNotification(context: Context, gainDb: Float) {
            if (!PreampPrefs(context).enabled) return
            context.getSystemService(NotificationManager::class.java)
                ?.notify(NOTIF_ID, notification(context, gainDb))
        }

        private fun notification(context: Context, gainDb: Float): Notification {
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val stop = PendingIntent.getService(
                context, 1,
                Intent(context, PreampForegroundService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_preamp)
                .setContentTitle("Audio Preamp")
                .setContentText(PreampMath.formatDb(gainDb))
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Disable", stop).build())
                .build()
        }
    }
}
