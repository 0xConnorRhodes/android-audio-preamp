package com.connor.audiopreamp

/**
 * Parses `dumpsys media.audio_flinger` into the one fact the session catcher
 * needs: which output threads carry a session-0 (output-mix) effect chain,
 * and which thread each playback session is playing on. A session whose
 * thread has the session-0 chain is covered by the global preamp engine;
 * attaching a per-session effect there would double the attenuation
 * (the "BT-switch silence" bug, per-app edition). Sessions on other threads
 * are the Google-reply class the session-0 engine misses.
 *
 * Two dump layouts exist in the wild (both seen on real dumps): the AVD /
 * Android 15 layout prints track rows as `Id Active Client Session Port ...`
 * while the Pixel prints `Active Id Client Session Port ...` — see the test
 * fixtures. Parsers are tolerant: anything unparseable yields null and the
 * caller must treat coverage as UNKNOWN (skip the catch, keep today's
 * behavior) rather than guess.
 */
object AudioFlingerCoverage {

    data class ThreadInfo(
        /** Thread name, e.g. "AudioOut_D" / "AudioOut_15". */
        val name: String,
        /** Thread block contains a session-0 effect chain. */
        val hasSession0Chain: Boolean,
        /** Audio sessions with tracks on this thread. */
        val sessions: Set<Int>,
    )

    data class Coverage(
        val threads: List<ThreadInfo>,
        /** True when at least one mixer thread shows a session-0 chain —
         *  i.e. the classic output-mix mechanism is active (real devices).
         *  False means remap mode (Android 15 AVD: the deprecated session-0
         *  attach leaves NO chains; coverage is unknowable from dumpsys). */
        val classicMode: Boolean,
        /** Lines that looked like live track rows but failed to parse —
         *  shipped as af_row_diag telemetry so an unseen platform row shape
         *  surfaces instead of silently downgrading coverage to UNKNOWN
         *  (the v19 Pixel failure was invisible exactly like this). */
        val unparsedTrackRows: List<String> = emptyList(),
    )

    /** Thread whose track set contains [session], or null. */
    fun threadOf(coverage: Coverage, session: Int): ThreadInfo? =
        coverage.threads.firstOrNull { session in it.sessions }

    /** Where is [session] playing? null = no positive evidence (session not
     *  in any track table — could be stopped, or the row shape unparseable).
     *  Callers must treat null as UNKNOWN: skip, never attach. */
    fun locate(coverage: Coverage, session: Int): ThreadInfo? = threadOf(coverage, session)

    /** All sessions with live tracks across every mixer thread. */
    fun allSessions(coverage: Coverage): Set<Int> =
        coverage.threads.flatMapTo(mutableSetOf()) { it.sessions }

    /**
     * Parses the session→usage evidence from `dumpsys audio` into
     * session -> (usage, contentType). Two line shapes exist and BOTH must
     * be parsed — the v20 phone test proved the event log alone is not
     * enough:
     *
     * 1. PlaybackActivityMonitor event log (chronological, unbounded — old
     *    entries scroll out of any tail, which is exactly what happened to
     *    the long-lived Google-app players):
     *
     *      11-12 19:43:05:439 new player piid:231 uid/pid:10165/2199 type:android.media.AudioTrack attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_SPEECH flags=0x800 tags= bundle=null session:273
     *
     * 2. The live players table (bounded: current players only, carries
     *    sessionId: instead of session:):
     *
     *      AudioPlaybackConfiguration piid:19455 deviceIds:[] type:android.media.MediaPlayer u/pid:10353/20116 state:idle attr:AudioAttributes: usage=USAGE_UNKNOWN content=CONTENT_TYPE_UNKNOWN flags=0x800(...)  tags= bundle=null sessionId:7281 mutedState:none  FormatInfo{...}
     *
     * Started players are preferred over idle ones for the same session.
     * Session 0 (SoundPool shared session) is skipped.
     */
    object PlayerEvents {

        private val NEW_PLAYER = Regex(
            "new player piid:(\\d+).*?usage=(\\S+) content=(\\S+).*?session:(\\d+)",
        )
        private val PLAYER_CONFIG = Regex(
            "AudioPlaybackConfiguration piid:(\\d+).*?state:(\\S+) attr:.*?usage=(\\S+) content=(\\S+).*?sessionId:(\\d+)",
        )

        /** session -> (usage name, content name), e.g. "USAGE_MEDIA". */
        fun parse(text: String): Map<Int, Pair<String, String>> {
            val out = mutableMapOf<Int, Pair<String, String>>()
            // Pass 1: players not currently started (event log + idle rows).
            for (line in text.lineSequence()) {
                if (line.contains("AudioPlaybackConfiguration") &&
                    !line.contains("state:started")
                ) {
                    val m = PLAYER_CONFIG.find(line) ?: continue
                    val sid = m.groupValues[5].toIntOrNull() ?: continue
                    if (sid != 0) out[sid] = m.groupValues[3] to m.groupValues[4]
                } else {
                    val m = NEW_PLAYER.find(line) ?: continue
                    val sid = m.groupValues[4].toIntOrNull() ?: continue
                    if (sid != 0) out[sid] = m.groupValues[2] to m.groupValues[3]
                }
            }
            // Pass 2: started players win (their attributes describe what
            // is actually playing now).
            for (line in text.lineSequence()) {
                if (!line.contains("state:started")) continue
                val m = PLAYER_CONFIG.find(line) ?: continue
                val sid = m.groupValues[5].toIntOrNull() ?: continue
                if (sid != 0) out[sid] = m.groupValues[3] to m.groupValues[4]
            }
            return out
        }
    }

    fun parse(dump: String): Coverage? {
        if (dump.isBlank()) return null
        val threads = mutableListOf<ThreadInfo>()
        val unparsed = mutableListOf<String>()
        // Split into thread blocks; blocks start at "Output thread ... name X, tid N".
        val blocks = splitThreadBlocks(dump)
        for ((name, block) in blocks) {
            val hasS0 = Regex("""(\d+) effects for session 0\b""").containsMatchIn(block)
            // Live track table: rows between the "Type     Id Active" header and
            // the next blank / section line. Historical "Local log:" rows carry
            // timestamps and must not match — they are filtered by the strict
            // shape below (no leading timestamp, bounded token count).
            val sessions = mutableSetOf<Int>()
            // parseTrackRow is discriminating enough (timestamps, column
            // headers, log lines all fail the token shape) — no need to
            // anchor on a table header that differs across platforms.
            for (line in block.lineSequence()) {
                val s = parseTrackRow(line)
                if (s != null) {
                    sessions += s
                } else if (looksLikeTrackRow(line)) {
                    if (unparsed.size < UNPARSED_ROW_CAP) {
                        unparsed += line.trim().take(UNPARSED_ROW_LEN)
                    }
                }
            }
            threads += ThreadInfo(name, hasS0, sessions)
        }
        if (threads.isEmpty()) return null
        return Coverage(threads, threads.any { it.hasSession0Chain }, unparsed)
    }

    /** Cheap pre-filter for "this looks like a live track row but didn't
     *  parse" — the diag telemetry must not fill up with log noise, but must
     *  not miss an unknown row layout either. Tuned against the noise the
     *  v20 phone test actually shipped ("Blocked in write: no" and the
     *  port-state table "1 no 0 0 0 full 0 0"): a real row is at least 5
     *  tokens and carries either a pid/uid client or a yes/no Active column
     *  plus a session-sized id (>= 10). */
    internal fun looksLikeTrackRow(line: String): Boolean {
        val s = line.trim()
        if (s.isEmpty()) return false
        if (Regex("""^\d\d-\d\d \d\d:\d\d:\d\d""").containsMatchIn(s)) return false
        if (s.contains("piid:") || s.contains("AudioPlaybackConfiguration")) return false
        val t = s.split(Regex("""\s+"""))
        if (t.size < 5) return false
        val hasClient = t.any { it.matches(Regex("""\d+/\d+""")) }
        if (hasClient) return true
        val hasActive = t.any { it == "yes" || it == "no" }
        val hasSessionish = t.any { it.matches(Regex("""\d+""")) && it.length >= 2 }
        return hasActive && hasSessionish
    }

    private const val UNPARSED_ROW_CAP = 8
    private const val UNPARSED_ROW_LEN = 160

    /** (threadName, block) pairs, blocks in dump order. */
    private fun splitThreadBlocks(dump: String): List<Pair<String, String>> {
        val header = Regex("""Output thread \w+, name (\S+?), tid \d+, type \d+""")
        val out = mutableListOf<Pair<String, String>>()
        val matches = header.findAll(dump).toList()
        for ((i, m) in matches.withIndex()) {
            val start = m.range.last + 1
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else dump.length
            out += m.groupValues[1] to dump.substring(start, end)
        }
        return out
    }

    /**
     * One live track-table row -> session id, or null.
     * Row shapes (tokens after optional leading type letter/space):
     *   AVD:  "74 yes 5558 345 42 A 0x000 ..."        (Id Active Client Session Port)
     *   Pixel:"yes 89 7825/10345 465 57 S 0x201 ..."  (Active Id Client Session Port)
     * Client on the Pixel is "pid/uid". Historical rows ("Local log:" entries)
     * start with "MM-dd HH:mm:ss" and fail the token shape.
     */
    internal fun parseTrackRow(line: String): Int? {
        val s = line.trim()
        if (s.isEmpty()) return null
        if (Regex("""^\d\d-\d\d \d\d:\d\d:\d\d""").containsMatchIn(s)) return null
        val t = s.split(Regex("""\s+"""))
        // strip a leading type token (S / T / single letters, or empty from trim)
        var i = 0
        if (t[i].length <= 2 && !t[i].contains('/') && t[i].toIntOrNull() == null &&
            t[i] != "yes" && t[i] != "no"
        ) i++
        if (i + 5 > t.size) return null
        val idActive = t[i] to t.getOrNull(i + 1)
        val (client, session) = if (idActive.second == "yes" || idActive.second == "no") {
            // AVD layout: Id Active Client Session
            t.getOrNull(i + 2) to t.getOrNull(i + 3)
        } else if (idActive.first == "yes" || idActive.first == "no") {
            // Pixel layout: Active Id Client Session
            t.getOrNull(i + 1)?.let { id -> t.getOrNull(i + 2)?.let { c -> c to t.getOrNull(i + 3) } }
                ?: return null
        } else {
            return null
        }
        val sid = session?.toIntOrNull() ?: return null
        // client pid must parse (plain pid or pid/uid)
        val pid = client?.substringBefore('/')?.toIntOrNull() ?: return null
        if (pid <= 0) return null
        return sid
    }
}
