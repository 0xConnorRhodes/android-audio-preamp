package com.connor.audiopreamp

import android.os.IBinder
import android.util.Log

/**
 * Runs inside a Shizuku-spawned process (shell uid). Jobs:
 *
 *  1. Fallback EFFECT host (only when the app's own process can't insert a
 *     session-0 effect) — same engine chain as in-app.
 *  2. WATCHDOG — the app hands us a binder token via [watch]; if the app
 *     process dies for ANY reason (crash, OOM kill, force stop) while
 *     attenuating, we pause the active media session from this process,
 *     which force-stop of the app cannot touch. The pause runs detached
 *     (a backgrounded shell child) because Shizuku stops this process
 *     moments after the client binder dies.
 *  3. DIAGNOSTICS — [dumpAf] returns a filtered `dumpsys media.audio_flinger`
 *     excerpt (shell uid can run dumpsys; the app uid can't), for the
 *     telemetry that debugs route-dependent failures.
 */
class PreampUserService : IPreampService.Stub() {

    private var engine: PreampEngine? = null
    private var lastError: String? = null
    private var gainDb: Float = 0f
    private var watched: IBinder? = null

    /** Binder calls can arrive on multiple binder threads (the client calls
     *  setGain/rearm from different coroutines); serialize engine mutation so
     *  a setGain racing a rearm can't orphan an effect on session 0 — same
     *  failure shape as the app-process engine race (BT-switch silence). */
    private val engineLock = Any()

    private val deathRecipient = IBinder.DeathRecipient {
        val g = gainDb
        if (g < 0) {
            Log.w("PreampWatchdog", "app died at ${g} dB — pausing media")
            // Detached: survives Shizuku tearing this process down. cmd is
            // native (fast); input is a slow app_process backup — parallel,
            // so neither blocks the other. No sleep: every ms here is
            // full-volume audio.
            runCatching {
                Runtime.getRuntime().exec(
                    arrayOf(
                        "sh", "-c",
                        "(cmd media_session dispatch pause & input keyevent 127 &) >/dev/null 2>&1 &",
                    )
                )
            }
        }
    }

    override fun setGain(gainDb: Float) {
        this.gainDb = gainDb
        synchronized(engineLock) {
            try {
                if (engine == null) engine = PreampEngine.create()
                engine!!.setGain(gainDb)
                lastError = null
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                runCatching { engine?.release() }
                engine = null
            }
        }
    }

    /** Fresh effect on the current active output thread; old one released
     *  only after the new one is armed (no gap back to full volume). */
    override fun rearm(gainDb: Float) {
        this.gainDb = gainDb
        synchronized(engineLock) {
            val old = engine
            try {
                engine = PreampEngine.swapIn(old, gainDb)
                lastError = null
            } catch (e: Exception) {
                // Attach failed: old (if any) is still live and attenuating —
                // keep it, just record the failure.
                if (old != null) engine = old
                lastError = "rearm: " + (e.message ?: e.javaClass.simpleName)
            }
        }
    }

    override fun effectHealthy(gainDb: Float): Boolean {
        val e = synchronized(engineLock) { engine } ?: return false
        return e.applied(gainDb)
    }

    override fun dumpAf(): String {
        // Stamp the dump with the service's build. The app compares it with
        // its own SOURCE_HASH: Shizuku keeps a RUNNING service process when
        // the version constant is unchanged, so a stale shell-uid process
        // can serve dumps from an older APK's pipeline — that is how the
        // v21 players-table change never reached the Pixel (125/125
        // no_usage_evidence at 13:48Z with zero parse failures). A stale
        // service must be visible in one telemetry event, not inferred.
        // The line is ignored by every parser (2 tokens; not a track row).
        val stamp = "# preamp-svc ${BuildConfig.SOURCE_HASH}\n"
        // Three sections:
        //  1. full thread dump with per-thread noise RANGE-deleted (sed):
        //     signal-power histories and Local log: track histories run to
        //     megabytes and evolve between Android versions — delete from
        //     each marker to the next thread header, then grep -v the
        //     remaining line-noise. 120 KB cap.
        //  2. dumpsys audio player table — the ACTIVE playback's attributes
        //     and routed device.
        //  3. guaranteed-complete thread SUMMARY (threads, devices, effect
        //     chains, active-track counts) — immune to any new noise
        //     pattern flooding section 1.
        runCatching {
            val cmd =
                "(dumpsys media.audio_flinger 2>/dev/null | " +
                    "awk '/^(Output|Input) thread/{keep=1} " +
                    "/Local log:/{keep=0} keep' | " +
                    "grep -vE 'removeTrack_l|threadLoop_standby|ExtendedTimestamp|FastMixer|monoPipe|BOOTTIME offset|Command\\{|Reply\\{|AT::|CFG_EVENT' | head -c 120000; " +
                    "echo; echo '===== dumpsys audio players ====='; " +
                    "dumpsys audio 2>/dev/null | " +
                    "grep -E ' new player ' | tail -c 4000; " +
                    "dumpsys audio 2>/dev/null | " +
                    "grep -E 'AudioPlaybackConfiguration piid:' | tail -c 10000; " +
                    "echo; echo '===== thread summary ====='; " +
                    "dumpsys media.audio_flinger 2>/dev/null | " +
                    "grep -E 'Output thread|Input thread|I/O handle|Output devices|Effect Chains|of which|AudioStreamOut.*flags|Session State|session.*cnt' | head -c 8000; " +
                    "echo; echo '===== effect chains detail ====='; " +
                    "dumpsys media.audio_flinger 2>/dev/null | " +
                    "grep -A4 'Effect Chains' | head -c 6000)"
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            return stamp + text
        }.onFailure { Log.w("PreampWatchdog", "dumpAf failed: $it") }
        return ""
    }

    /** Run `sh -c <cmd>` as shell uid. Output capped. */
    override fun runCmd(cmd: String): String = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
        // 64 KB: `pm list packages -U` is the uid→package map for catcher
        // telemetry. The old 16 KB cap truncated it mid-alphabet.
        val text = p.inputStream.bufferedReader().use { it.readText() }.take(65536)
        p.waitFor()
        text
    }.getOrElse { "error: ${it.message}" }

    override fun watch(gainDb: Float, b: IBinder) {
        this.gainDb = gainDb
        val old = watched
        if (old != null && old != b) runCatching { old.unlinkToDeath(deathRecipient, 0) }
        runCatching { b.linkToDeath(deathRecipient, 0) }
        watched = b
    }

    /** Pause the active media session from this (shell) uid — app-uid
     * dispatchMediaKeyEvent is a silent no-op on modern Android. */
    override fun pause() {
        Log.w("PreampWatchdog", "pause requested by app")
        runCatching {
            Runtime.getRuntime().exec(
                arrayOf(
                    "sh", "-c",
                    "(cmd media_session dispatch pause & input keyevent 127 &) >/dev/null 2>&1 &",
                )
            )
        }
    }

    override fun clear() {
        synchronized(engineLock) {
            runCatching { engine?.release() }
            engine = null
            lastError = null
        }
        watched?.let { runCatching { it.unlinkToDeath(deathRecipient, 0) } }
        watched = null
    }

    override fun status(): String {
        val (e, err) = synchronized(engineLock) { engine to lastError }
        val watch = if (watched != null) " +watchdog" else ""
        val health = when {
            e == null -> ""
            e.applied(gainDb) -> ""
            else -> " [NOT APPLIED]"
        }
        return when {
            err != null -> "error: $err$watch"
            e != null -> "active ${gainDb} dB (${e.describe}, uid ${android.os.Process.myUid()}, Shizuku)$health$watch"
            else -> "watchdog${if (gainDb < 0) "" else " (gain >= 0)"}$watch"
        }
    }
}
