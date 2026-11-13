package com.connor.audiopreamp

import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.util.Log
import com.connor.audiopreamp.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Catches the playback the session-0 (output-mix) engine misses — the Google
 * app's voice-search reply class: media-volume speech that AudioFlinger
 * routes to an output thread WITHOUT the session-0 chain (short speech goes
 * to the primary/low-latency thread; the output-mix DP lives on the
 * deep-buffer thread where long media plays). Same contract as the rest of
 * the app: leave covered audio alone.
 *
 * Everything is driven by shell dumps via the bound Shizuku service (see
 * [PreampUserService.dumpAf]); `AudioPlaybackConfiguration.getAudioSessionId`
 * is reflection-blocked on modern Android, so no framework listener can
 * supply session ids — the dump IS the source of truth:
 *
 * - `dumpsys media.audio_flinger`: which mixer thread has the session-0
 *   effect chain, and which sessions have live tracks ([AudioFlingerCoverage]).
 * - `dumpsys audio` "new player" events: session -> usage/content
 *   ([PlayerEvents]) — the usage filter that keeps UI sounds and call
 *   audio out.
 *
 * A public [AudioManager.AudioPlaybackCallback] (no session ids, just a
 * "something changed" pulse) plus a 2 s poll both trigger [sweepOnce]:
 * attach a per-session [PreampEffect] at the preamp gain to every session
 * with POSITIVE evidence of being on a chain-less thread; never attach when
 * evidence is missing (fail-safe against unparseable dumps); drop the
 * effect when the session leaves the mixer tables. On remap platforms
 * (Android 15+ AVD: no session-0 chains exist anywhere) skip everything.
 * [override] exists for e2e only.
 */
class PreampSessionCatcher(
    private val scope: CoroutineScope,
    private val engineFactory: (Int) -> PreampEffect,
    /** Dump probe: parsed coverage + player events, null when unavailable
     *  (Shizuku down, dump empty, parse failed — the controller logs why). */
    private val probe: suspend () -> ProbeData?,
    /** Telemetry sink (Telemetry.event in prod, captured in tests). */
    private val report: (type: String, payload: Map<String, Any?>) -> Unit =
        { type, payload -> Telemetry.event(type, payload) },
    /** Injected clock for the report rate limiter (tests). */
    private val clock: () -> Long = System::currentTimeMillis,
) {

    data class ProbeData(
        val coverage: AudioFlingerCoverage.Coverage?,
        /** session -> (usage name, content name) from dumpsys audio events. */
        val usages: Map<Int, Pair<String, String>>,
        /** Live-looking track rows the coverage parser rejected — shipped as
         *  af_row_diag so an unknown platform row shape surfaces instead of
         *  silently downgrading every decision to UNKNOWN (v19 shipped a
         *  parser whose only Pixel evidence was idle dumps). */
        val unparsedTrackRows: List<String> = emptyList(),
        /** True when the Shizuku service's build stamp differs from this
         *  app's — the shell process is an older APK's code (v21 shipped
         *  a pipeline change that never ran on the Pixel for exactly this
         *  reason). Always echoed in catcher_sweep telemetry. */
        val svcStale: Boolean = false,
    )

    sealed interface Decision {
        /** Attached a per-session effect. */
        data object Caught : Decision

        /** Thread has the session-0 chain — the output-mix engine covers it. */
        data object Covered : Decision

        /** No coverage evidence (remap mode / probe failed / absent from tables). */
        data object Unknown : Decision

        /** Excluded by usage (UI sounds, call audio). */
        data object Excluded : Decision
    }

    /** e2e lever: force the coverage decision (null = normal probing). */
    @Volatile var override: Boolean? = null

    private val mutex = Mutex()
    private val engines = HashMap<Int, PreampEffect>()
    private val caughtAt = HashMap<Int, Long>()
    private val nudge = Channel<Unit>(Channel.CONFLATED)
    private var loop: Job? = null

    /** Sessions caught right now — exposed for tests and leak accounting. */
    val sessionCount: Int get() = engines.size

    /** Current gain (dB), or null when the preamp is off. */
    @Volatile var currentGain: Float? = null

    /** Per-key rate limiting for sweep reports; sweepOnce is serialized on
     *  the mutex so a plain map is fine. */
    private val lastReport = HashMap<String, Long>()

    private fun mayReport(key: String, minMs: Long): Boolean {
        val now = clock()
        val last = lastReport[key]
        if (last != null && now - last < minMs) return false
        lastReport[key] = now
        return true
    }

    /**
     * One decision pass over the latest dump. Serialized by [mutex]; called
     * from the sweep loop (poll + nudges). A probe with data emits a
     * rate-limited catcher_sweep summary (sessions seen per decision, row
     * diag) — the probe-failure path reports through the controller, which
     * knows WHY the probe was unavailable.
     */
    internal suspend fun sweepOnce() {
        val gain = currentGain ?: return
        mutex.withLock {
            val data = probe() ?: return
            val coverage = data.coverage
            val now = clock()
            val decisions = HashMap<String, Int>()
            var released = 0
            // Decide every live session we haven't handled yet.
            if (coverage != null) {
                for (sid in AudioFlingerCoverage.allSessions(coverage).sorted()) {
                    if (sid == 0 || engines.containsKey(sid)) continue
                    val decision = decide(sid, data.usages[sid], coverage)
                    decisions.merge(decision.toString().lowercase(), 1) { a, b -> a + b }
                    Log.i(TAG, "session $sid usage=${data.usages[sid]} -> $decision")
                    if (decision == Decision.Caught) {
                        try {
                            val e = engineFactory(sid)
                            e.setGain(gain)
                            engines[sid] = e
                            caughtAt[sid] = now
                            Log.i(TAG, "attached ${e.describe} @ ${gain}dB")
                            report(
                                "catcher_attached",
                                mapOf(
                                    "session" to sid,
                                    "engine" to e.describe,
                                    "gain_db" to gain,
                                    "engines_live" to PreampEngine.liveCount,
                                ),
                            )
                        } catch (ex: Exception) {
                            Log.w(TAG, "attach failed for session $sid: $ex")
                            report(
                                "catcher_attach_failed",
                                mapOf(
                                    "session" to sid,
                                    "error" to (ex.message ?: ex.javaClass.simpleName),
                                ),
                            )
                        }
                    }
                }
            }
            // Attached sessions whose track left the mixer: release.
            for (sid in engines.keys.toList()) {
                val stillLive = coverage != null &&
                    AudioFlingerCoverage.locate(coverage, sid) != null
                if (!stillLive) {
                    releaseLocked(sid, "left_mixer")
                    released++
                }
            }
            // v19 shipped silent: probe failures and sweep outcomes were both
            // invisible unless a session happened to be judged. Summaries +
            // row diag make every sweep leave evidence.
            if (mayReport("sweep", SWEEP_REPORT_MS)) {
                report(
                    "catcher_sweep",
                    mapOf(
                        "sessions" to (coverage?.let { AudioFlingerCoverage.allSessions(it).size } ?: 0),
                        "decisions" to decisions,
                        "released" to released,
                        "caught" to engines.size,
                        "engines_live" to PreampEngine.liveCount,
                        "svc_stale" to data.svcStale,
                    ),
                )
            }
            if (data.unparsedTrackRows.isNotEmpty() && mayReport("rows", ROW_DIAG_MS)) {
                report("af_row_diag", mapOf("rows" to data.unparsedTrackRows))
            }
        }
    }

    /** Decide one session; [usage] null = no evidence (skip). */
    internal suspend fun decide(
        session: Int,
        usage: Pair<String, String>?,
        coverage: AudioFlingerCoverage.Coverage,
    ): Decision {
        if (usage != null && usage.first in EXCLUDED_USAGES) {
            report(
                "player_seen",
                mapOf(
                    "session" to session,
                    "usage" to usage.first,
                    "content" to usage.second,
                    "decision" to "excluded_usage",
                ),
            )
            return Decision.Excluded
        }
        val forced = override
        if (forced != null) {
            report(
                "player_seen",
                mapOf(
                    "session" to session,
                    "usage" to usage?.first,
                    "content" to usage?.second,
                    "decision" to if (forced) "forced_uncovered" else "forced_covered",
                ),
            )
            return if (forced) Decision.Caught else Decision.Covered
        }
        if (usage == null) {
            report(
                "player_seen",
                mapOf(
                    "session" to session,
                    "decision" to "no_usage_evidence",
                ),
            )
            return Decision.Unknown
        }
        if (!coverage.classicMode) {
            // Remap platform: no session-0 chain anywhere; coverage per
            // session is unknowable — never risk double attenuation.
            report(
                "player_seen",
                mapOf(
                    "session" to session,
                    "usage" to usage.first,
                    "content" to usage.second,
                    "decision" to "remap_mode",
                ),
            )
            return Decision.Unknown
        }
        val t = AudioFlingerCoverage.locate(coverage, session)
        val d = when {
            t == null -> Decision.Unknown // no positive evidence in track tables
            t.hasSession0Chain -> Decision.Covered
            else -> Decision.Caught
        }
        report(
            "player_seen",
            mapOf(
                "session" to session,
                "usage" to usage.first,
                "content" to usage.second,
                "decision" to d.toString().lowercase(),
            ),
        )
        return d
    }

    fun setGain(gainDb: Float?) {
        currentGain = gainDb
        if (gainDb == null) return
        scope.launch {
            mutex.withLock {
                engines.values.forEach { runCatching { it.setGain(gainDb) } }
            }
        }
    }

    suspend fun releaseAll() {
        mutex.withLock {
            for (sid in engines.keys.toList()) releaseLocked(sid, "deactivate")
        }
    }

    private suspend fun releaseLocked(session: Int, why: String) {
        val e = engines.remove(session) ?: return
        caughtAt.remove(session)
        runCatching { e.release() }
        Log.i(TAG, "released session $session ($why)")
        report(
            "catcher_released",
            mapOf("session" to session, "why" to why, "engines_live" to PreampEngine.liveCount),
        )
    }

    /** Kick the sweep loop (playback changed). Cheap, callable anywhere. */
    fun poke() {
        nudge.trySend(Unit)
    }

    /**
     * Sweep loop: nudges wake it immediately; otherwise a 2 s poll keeps
     * coverage fresh (a paused/resumed track, a route switch). Probe runs
     * are serialized on the mutex; the loop dies with the scope.
     */
    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            while (true) {
                // Consume any pending nudges, then sweep once.
                nudge.tryReceive()
                runCatching { sweepOnce() }
                    .onFailure { Log.w(TAG, "sweep failed: $it") }
                // Wake early on the next nudge, else poll.
                val t = launch { delay(POLL_MS); nudge.trySend(Unit) }
                nudge.receive() // suspends until a nudge arrives
                t.cancel()
            }
        }
    }

    fun stop() {
        loop?.cancel()
        loop = null
    }

    companion object {
        private const val TAG = "PreampCatcher"

        /** Poll cadence; nudges (playback changes) sweep sooner. */
        const val POLL_MS = 2_000L

        /** catcher_sweep summary cadence — evidence without spam. */
        const val SWEEP_REPORT_MS = 30_000L

        /** af_row_diag cadence (unknown live row shapes). */
        const val ROW_DIAG_MS = 10 * 60_000L

        /** Usage names that must never get a per-session preamp. */
        val EXCLUDED_USAGES = setOf(
            "USAGE_ASSISTANCE_SONIFICATION",
            "USAGE_VOICE_COMMUNICATION",
            "USAGE_VOICE_COMMUNICATION_SIGNALLING",
        )
    }
}

/**
 * Playback-changed pulse for the catcher: framework playback configs
 * changed. NO session ids are read here (`getAudioSessionId` is hidden and
 * reflection-blocked); the public callback only triggers a sweep so the
 * catcher reacts in well under the poll interval.
 */
class CatcherPlaybackCallback(
    private val poke: () -> Unit,
) : AudioManager.AudioPlaybackCallback() {

    override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
        Log.d("PreampCatcher", "playback configs: ${configs.size}")
        poke()
    }
}
