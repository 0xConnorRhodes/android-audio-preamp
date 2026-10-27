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
    private var gainMb: Int = 0
    private var watched: IBinder? = null

    private val deathRecipient = IBinder.DeathRecipient {
        val g = gainMb
        if (g < 0) {
            Log.w("PreampWatchdog", "app died at ${g / 10f} dB — pausing media")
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

    override fun setGain(gainMb: Int) {
        this.gainMb = gainMb
        try {
            if (engine == null) engine = PreampEngine.create()
            engine!!.setGain(gainMb / 10f)
            lastError = null
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            runCatching { engine?.release() }
            engine = null
        }
    }

    /** Fresh effect on the current active output thread; old one released
     *  only after the new one is armed (no gap back to full volume). */
    override fun rearm(gainMb: Int) {
        this.gainMb = gainMb
        val old = engine
        try {
            engine = PreampEngine.swapIn(old, gainMb / 10f)
            lastError = null
        } catch (e: Exception) {
            // Attach failed: old (if any) is still live and attenuating —
            // keep it, just record the failure.
            if (old != null) engine = old
            lastError = "rearm: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    override fun effectHealthy(gainMb: Int): Boolean {
        val e = engine ?: return false
        return e.applied(gainMb / 10f)
    }

    override fun dumpAf(): String {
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
                    "sed -E '/Signal power history|Local log:/,/(Output|Input) thread/d' | " +
                    "grep -vE 'removeTrack_l|threadLoop_standby|ExtendedTimestamp|FastMixer|monoPipe|BOOTTIME offset|Command\\{|Reply\\{|AT::|CFG_EVENT' | head -c 120000; " +
                    "echo; echo '===== dumpsys audio players ====='; " +
                    "dumpsys audio 2>/dev/null | " +
                    "grep -iE 'piid|usage|content.type|state|device|codec|attributes' | head -c 6000; " +
                    "echo; echo '===== thread summary ====='; " +
                    "dumpsys media.audio_flinger 2>/dev/null | " +
                    "grep -E 'Output thread|Input thread|I/O handle|Output devices|Effect Chains|of which|AudioStreamOut.*flags|Session State|session.*cnt' | head -c 8000)"
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            return text
        }.onFailure { Log.w("PreampWatchdog", "dumpAf failed: $it") }
        return ""
    }

    /** Run `sh -c <cmd>` as shell uid. Output capped. */
    override fun runCmd(cmd: String): String = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
        val text = p.inputStream.bufferedReader().use { it.readText() }.take(16384)
        p.waitFor()
        text
    }.getOrElse { "error: ${it.message}" }

    override fun watch(gainMb: Int, b: IBinder) {
        this.gainMb = gainMb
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
        runCatching { engine?.release() }
        engine = null
        lastError = null
        watched?.let { runCatching { it.unlinkToDeath(deathRecipient, 0) } }
        watched = null
    }

    override fun status(): String {
        val e = engine
        val watch = if (watched != null) " +watchdog" else ""
        val health = when {
            e == null -> ""
            e.applied(gainMb / 10f) -> ""
            else -> " [NOT APPLIED]"
        }
        return when {
            lastError != null -> "error: $lastError$watch"
            e != null -> "active ${gainMb / 10f} dB (${e.describe}, uid ${android.os.Process.myUid()}, Shizuku)$health$watch"
            else -> "watchdog${if (gainMb < 0) "" else " (gain >= 0)"}$watch"
        }
    }
}
