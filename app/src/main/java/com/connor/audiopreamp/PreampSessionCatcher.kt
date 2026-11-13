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
    /** Dump probe: parsed coverage + player events, null when unavailable. */
    private val probe: suspend () -> ProbeData?,
) {

    data class ProbeData(
        val coverage: AudioFlingerCoverage.Coverage?,
        /** session -> (usage name, content name) from dumpsys audio events. */
        val usages: Map<Int, Pair<String, String>>,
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

    /**
     * One decision pass over the latest dump. Serialized by [mutex]; called
     * from the sweep loop (poll + nudges).
     */
    internal suspend fun sweepOnce() {
        val gain = currentGain ?: return
        mutex.withLock {
            val data = probe() ?: return
            val coverage = data.coverage
            val now = System.currentTimeMillis()
            // Decide every live session we haven't handled yet.
            if (coverage != null) {
                for (sid in AudioFlingerCoverage.allSessions(coverage).sorted()) {
                    if (sid == 0 || engines.containsKey(sid)) continue
                    val decision = decide(sid, data.usages[sid], coverage)
                    Log.i(TAG, "session $sid usage=${data.usages[sid]} -> $decision")
                    if (decision == Decision.Caught) {
                        try {
                            val e = engineFactory(sid)
                            e.setGain(gain)
                            engines[sid] = e
                            caughtAt[sid] = now
                            Log.i(TAG, "attached ${e.describe} @ ${gain}dB")
                            Telemetry.event(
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
                            Telemetry.event(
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
                if (!stillLive) releaseLocked(sid, "left_mixer")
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
            Telemetry.event(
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
            Telemetry.event(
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
            Telemetry.event(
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
            Telemetry.event(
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
        Telemetry.event(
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
        Telemetry.event(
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
