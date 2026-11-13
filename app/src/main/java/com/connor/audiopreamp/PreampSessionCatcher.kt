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
        /** Full player rows (uid, package, session:-1 AAudio). Empty in
         *  tests that only pass [usages]. */
        val players: List<AudioFlingerCoverage.PlayerEvents.Player> = emptyList(),
        /** uid → package from `pm list packages -U`. */
        val packages: Map<Int, String> = emptyMap(),
    )

    sealed interface Decision {
        val wire: String

        /** Attached a per-session effect. */
        data object Caught : Decision { override val wire = "caught" }

        /** Thread has the session-0 chain — the output-mix engine covers it. */
        data object Covered : Decision { override val wire = "covered" }

        /** No coverage evidence (remap mode / probe failed / absent from tables). */
        data object Unknown : Decision { override val wire = "unknown" }

        /** Excluded by usage (UI sounds, call audio). */
        data object Excluded : Decision { override val wire = "excluded" }

        /** Track is in the table but not playing. Left alone so a paused
         *  YouTube session cannot grow a second effect. */
        data object Inactive : Decision { override val wire = "inactive" }

        /** MMAP / direct / offload / spatializer — an insert effect cannot
         *  hear this stream. The AAudio policy is what moves the next one
         *  onto a mixer. */
        data object DirectBypass : Decision { override val wire = "direct_bypass" }

        /** CONTENT_TYPE_MUSIC on a mixer. The session-0 engine already
         *  covers music the user hears; a per-session effect here would
         *  stack on it. */
        data object Music : Decision { override val wire = "music" }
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

    /** Last decision reported per session, so a long-lived paused track
     *  does not emit player_seen on every 2 s sweep (v22 shipped 736 of
     *  those for four uids). */
    private val reported = HashMap<Int, String>()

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
            // One decision per session. Prefer an active track, and a bypass
            // track over a mixer track, so a reply that also has a leftover
            // mixer row is classified by the path that is actually playing.
            if (coverage != null) {
                val grouped = coverage.threads.flatMap { thread ->
                    thread.tracks.map { track -> thread to track }
                }.groupBy { it.second.session }
                for (sid in grouped.keys.sorted()) {
                    if (sid == 0 || engines.containsKey(sid)) continue
                    val group = grouped.getValue(sid)
                    val chosen = group.firstOrNull { (t, tr) ->
                        tr.active && t.bypassesMixerEffects
                    } ?: group.firstOrNull { (_, tr) -> tr.active } ?: group.first()
                    val decision = decide(chosen.second, chosen.first, data)
                    decisions.merge(decision.wire, 1) { a, b -> a + b }
                    Log.i(TAG, "session $sid uid=${chosen.second.uid} -> $decision")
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
                                    "uid" to chosen.second.uid,
                                    "thread" to chosen.first.name,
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
                val live = AudioFlingerCoverage.allSessions(coverage)
                reported.keys.retainAll { it in live }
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

    /** Decide one track. Missing usage on a mixer track means skip. */
    internal fun decide(
        track: AudioFlingerCoverage.Track,
        thread: AudioFlingerCoverage.ThreadInfo,
        data: ProbeData,
    ): Decision {
        val player = playerFor(track, data)
        val usage = player?.usage
        val content = player?.content
        val pkg = player?.pkg?.takeIf { it.isNotEmpty() }
            ?: data.packages[track.uid].orEmpty()
        val join = when {
            player == null -> "none"
            player.session == track.session && track.session > 0 -> "session"
            player.session < 0 -> "aaudio_uid"
            else -> "session"
        }
        val forced = override
        val decision = when {
            usage != null && usage in EXCLUDED_USAGES -> Decision.Excluded
            forced != null -> if (forced) Decision.Caught else Decision.Covered
            thread.bypassesMixerEffects -> Decision.DirectBypass
            !track.active -> Decision.Inactive
            usage == null -> Decision.Unknown
            content == "CONTENT_TYPE_MUSIC" -> Decision.Music
            data.coverage?.classicMode != true -> Decision.Unknown
            thread.hasSession0Chain -> Decision.Covered
            else -> Decision.Caught
        }
        val wire = when {
            forced != null -> if (forced) "forced_uncovered" else "forced_covered"
            usage != null && usage in EXCLUDED_USAGES -> "excluded_usage"
            decision == Decision.Unknown && usage == null -> "no_usage_evidence"
            decision == Decision.Unknown -> "remap_mode"
            else -> decision.wire
        }
        if (reported[track.session] != wire) {
            reported[track.session] = wire
            report(
                "player_seen",
                mapOf(
                    "session" to track.session,
                    "uid" to track.uid,
                    "pid" to track.pid,
                    "package" to pkg,
                    "usage" to usage,
                    "content" to content,
                    "thread" to thread.name,
                    "thread_type" to thread.typeName,
                    "thread_flags" to thread.flags,
                    "route" to thread.route,
                    "active" to track.active,
                    "decision" to wire,
                    "join" to join,
                ),
            )
        }
        return decision
    }

    private fun playerFor(
        track: AudioFlingerCoverage.Track,
        data: ProbeData,
    ): AudioFlingerCoverage.PlayerEvents.Player? {
        if (data.players.isNotEmpty()) {
            return AudioFlingerCoverage.PlayerEvents.match(data.players, track.session, track.uid)
        }
        val usage = data.usages[track.session] ?: return null
        return AudioFlingerCoverage.PlayerEvents.Player(
            session = track.session,
            uid = track.uid,
            pid = track.pid,
            pkg = "",
            type = "",
            usage = usage.first,
            content = usage.second,
            started = true,
        )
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
