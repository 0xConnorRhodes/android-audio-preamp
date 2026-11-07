package com.connor.audiopreamp

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The in-app engine slot — THE single serialization point for local-host
 * engine create/swap/release. Every mutation goes through [mutex].
 *
 * Why this class exists: apply (slider/refresh/activate), rearm
 * (route-change healing) and deactivate used to mutate the controller's
 * `localEngine` field concurrently. Two racing rearms both swapped in from
 * the same old engine — one fresh engine was dropped from the field while
 * still ATTACHED to session 0 with its gain set. On the phone this surfaced
 * as "switch Bluetooth headsets → total silence": the orphan doubled the
 * attenuation (2 × -22 dB in series on the deep-buffer output thread) while
 * the tracked engine's health readback stayed perfect. Telemetry events
 * 15:46:59 on 2026-11-07 show exactly that: `rearm … LoudnessEnhancer` and
 * `rearm … DynamicsProcessing` 53 ms apart from the non-atomic rearm
 * scheduler. Keep all mutation inside the lock; callers only read.
 */
internal class LocalHost(private val createEngine: () -> PreampEffect) {

    sealed interface Outcome {
        /** Local host is live with this engine ([created] = new attach). */
        data class Ok(val engine: PreampEffect, val created: Boolean) : Outcome

        /** Local host disabled (forceShizuku) or a past create failed. */
        object Skipped : Outcome

        /** Engine construction threw this time; host is now failed-off. */
        data class Error(val error: String) : Outcome
    }

    private val mutex = Mutex()
    private var engine: PreampEffect? = null
    private var failed = false

    /** Set when engine construction fails; surfaced in the status card. */
    @Volatile
    var lastError: String = ""
        private set

    /** Cheap unsynchronized read (UI checks, watchdog decisions). Never
     *  mutate the returned engine's slot — mutation goes through methods. */
    fun peek(): PreampEffect? = engine

    suspend fun apply(gainDb: Float, forceShizuku: Boolean): Outcome = mutex.withLock {
        if (forceShizuku || failed) return@withLock Outcome.Skipped
        engine?.let {
            runCatching { it.setGain(gainDb) }
            return@withLock Outcome.Ok(it, created = false)
        }
        try {
            val e = createEngine()
            e.setGain(gainDb)
            engine = e
            Outcome.Ok(e, created = true)
        } catch (ex: Exception) {
            failed = true
            lastError = ex.message ?: ex.javaClass.simpleName
            Outcome.Error(lastError)
        }
    }

    /**
     * Fresh engine on the current active output thread; old one released
     * only after the new one is armed (a brief double-attenuation is the
     * safe failure direction). Null when no local engine exists — caller
     * should nudge the Shizuku host instead. Throws (keeping the old
     * engine live) if the fresh attach fails.
     */
    suspend fun swapIn(gainDb: Float): PreampEffect? = mutex.withLock {
        val old = engine ?: return@withLock null
        val fresh = createEngine()
        fresh.setGain(gainDb)
        old.release()
        engine = fresh
        fresh
    }

    /** deactivate(): release and re-arm the failed flag for next time. */
    suspend fun reset() = mutex.withLock {
        engine?.release()
        engine = null
        failed = false
        lastError = ""
    }

    /** activate(forceShizuku): local host is banned until reset(). */
    suspend fun disableForShizuku() = mutex.withLock {
        engine?.release()
        engine = null
        failed = true
    }
}
