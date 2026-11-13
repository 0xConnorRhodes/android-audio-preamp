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
 * fixtures. The Pixel's client column is `pid/uid` and the dump pads it, so
 * a live row is `7585/  10164` (slash, spaces, uid) rather than `7585/10164`.
 * Reading the uid as the session is what v22 did on the phone: every
 * player_seen "session" was a uid. Parsers are tolerant: anything
 * unparseable yields null and the caller must treat coverage as UNKNOWN
 * (skip the catch, keep today's behavior) rather than guess.
 *
 * Mixer threads (type 0) are the only place a DynamicsProcessing effect can
 * hear the samples. MMAP / DIRECT / OFFLOAD threads (the Google app's
 * AAudio voice reply is type MMAP_PLAYBACK with DIRECT|MMAP_NOIRQ) never
 * run the effect chain — attaching there is inaudible.
 */
object AudioFlingerCoverage {

    data class Track(
        val session: Int,
        val pid: Int,
        /** 0 when the row has a bare pid (AVD). */
        val uid: Int,
        val active: Boolean,
    )

    data class ThreadInfo(
        /** Thread name, e.g. "AudioOut_D" / "AudioOut_15" / "AudioMmapOut_45". */
        val name: String,
        /** Thread block contains a session-0 effect chain. */
        val hasSession0Chain: Boolean,
        /** Audio sessions with tracks on this thread. */
        val sessions: Set<Int>,
        /** dumpsys type number: 0 MIXER, 4 OFFLOAD, 5 MMAP, 7 SPATIALIZER. */
        val type: Int = 0,
        val typeName: String = "MIXER",
        /** Flag names from the AudioStreamOut line, e.g. "AUDIO_OUTPUT_FLAG_PRIMARY|...". */
        val flags: String = "",
        val tracks: List<Track> = emptyList(),
    ) {
        /**
         * Samples on this thread never pass an AudioFlinger insert effect.
         * Type 0 is the mixer. Anything else (mmap, offload, spatializer,
         * direct) is a bypass, and so is a mixer whose flags say DIRECT /
         * MMAP / OFFLOAD.
         */
        val bypassesMixerEffects: Boolean
            get() {
                if (type != 0) return true
                return flags.contains("MMAP") ||
                    flags.contains("COMPRESS_OFFLOAD") ||
                    flags.contains("AUDIO_OUTPUT_FLAG_DIRECT")
            }

        /** Short route name for telemetry: mixer / mmap / direct / spatializer. */
        val route: String
            get() = when {
                type == 7 || typeName.contains("SPATIALIZER") -> "spatializer"
                type == 5 || flags.contains("MMAP") -> "mmap"
                bypassesMixerEffects -> "direct"
                else -> "mixer"
            }
    }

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
     * Session 0 (SoundPool shared session) is skipped by [parse].
     *
     * AAudio is the exception: the Google voice reply's "new player" line
     * carries `session:-1` (no Java session) while the AudioFlinger track
     * has the real session. Those rows are kept in [parsePlayers] and joined
     * to the track by uid — never by treating the uid as a session.
     */
    object PlayerEvents {

        data class Player(
            val session: Int,
            val uid: Int,
            val pid: Int,
            val pkg: String,
            val type: String,
            val usage: String,
            val content: String,
            val started: Boolean,
        )

        private val NEW_PLAYER = Regex(
            """new player piid:\d+ uid/pid:(\d+)/(\d+)(?: package:(\S+))? type:(\S+) """ +
                """attr:.*?usage=(\S+) content=(\S+).*?session:(-?\d+)""",
        )
        private val PLAYER_CONFIG = Regex(
            """AudioPlaybackConfiguration piid:\d+.*?type:(\S+) u/pid:(\d+)/(\d+) state:(\S+) """ +
                """attr:.*?usage=(\S+) content=(\S+).*?sessionId:(-?\d+)""",
        )

        /**
         * session (>0) -> (usage name, content name). A started row always
         * wins over an idle one, in either order. Among rows that are not
         * started (the event-log "new player" lines), the later line wins.
         */
        fun parse(text: String): Map<Int, Pair<String, String>> {
            val out = mutableMapOf<Int, Pair<String, String>>()
            val started = mutableSetOf<Int>()
            for (p in parsePlayers(text)) {
                if (p.session <= 0) continue
                if (p.started) {
                    out[p.session] = p.usage to p.content
                    started += p.session
                } else if (p.session !in started) {
                    out[p.session] = p.usage to p.content
                }
            }
            return out
        }

        /**
         * Every player row, including `session:-1` AAudio. Event-log order
         * is preserved; a later started row for the same session is preferred
         * by [match].
         */
        fun parsePlayers(text: String): List<Player> {
            val out = mutableListOf<Player>()
            for (line in text.lineSequence()) {
                if (line.contains("AudioPlaybackConfiguration")) {
                    val m = PLAYER_CONFIG.find(line) ?: continue
                    // type, uid, pid, state, usage, content, session
                    out += Player(
                        session = m.groupValues[7].toIntOrNull() ?: continue,
                        uid = m.groupValues[2].toIntOrNull() ?: 0,
                        pid = m.groupValues[3].toIntOrNull() ?: 0,
                        pkg = "",
                        type = m.groupValues[1],
                        usage = m.groupValues[5],
                        content = m.groupValues[6],
                        started = m.groupValues[4] == "started",
                    )
                } else {
                    val m = NEW_PLAYER.find(line) ?: continue
                    // uid, pid, package?, type, usage, content, session
                    out += Player(
                        session = m.groupValues[7].toIntOrNull() ?: continue,
                        uid = m.groupValues[1].toIntOrNull() ?: 0,
                        pid = m.groupValues[2].toIntOrNull() ?: 0,
                        pkg = m.groupValues[3],
                        type = m.groupValues[4],
                        usage = m.groupValues[5],
                        content = m.groupValues[6],
                        started = false,
                    )
                }
            }
            return out
        }

        /**
         * Usage for one track. A real session id wins. `session:-1` players
         * (AAudio) join by uid and nothing else — a SoundPool row for the
         * same uid must not paint a different track's usage.
         */
        fun match(players: List<Player>, session: Int, uid: Int): Player? {
            val bySession = players.filter { it.session == session && session > 0 }
            bySession.firstOrNull { it.started }?.let { return it }
            bySession.lastOrNull()?.let { return it }
            if (uid <= 0) return null
            val aaudio = players.filter { it.uid == uid && it.session < 0 }
            return aaudio.firstOrNull { it.started } ?: aaudio.lastOrNull()
        }
    }

    /**
     * `pm list packages -U` → uid → package name. Used so a direct-path
     * track whose player row has scrolled out still names its owner
     * (the v22 reply's 24 kHz track was a uid with no player line).
     */
    object PackageUids {
        private val ROW = Regex("""package:(\S+)\s+uid:(\d+)""")

        fun parse(text: String): Map<Int, String> {
            val out = mutableMapOf<Int, String>()
            for (m in ROW.findAll(text)) {
                val uid = m.groupValues[2].toIntOrNull() ?: continue
                out.putIfAbsent(uid, m.groupValues[1])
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
        for ((header, block) in blocks) {
            val (name, typeNum, typeName) = header
            val hasS0 = Regex("""(\d+) effects for session 0\b""").containsMatchIn(block)
            val flags = FLAG_NAMES.find(block)?.groupValues?.get(1).orEmpty()
            // Live track table. Historical "Local log:" / AT:: rows carry
            // timestamps and must not match — parseTrackRow rejects them.
            val tracks = mutableListOf<Track>()
            for (line in block.lineSequence()) {
                val row = parseTrackRow(line)
                if (row != null) {
                    tracks += row
                } else if (looksLikeTrackRow(line)) {
                    if (unparsed.size < UNPARSED_ROW_CAP) {
                        unparsed += line.trim().take(UNPARSED_ROW_LEN)
                    }
                }
            }
            threads += ThreadInfo(
                name = name,
                hasSession0Chain = hasS0,
                sessions = tracks.map { it.session }.toSet(),
                type = typeNum,
                typeName = typeName,
                flags = flags,
                tracks = tracks,
            )
        }
        if (threads.isEmpty()) return null
        return Coverage(threads, threads.any { it.hasSession0Chain }, unparsed)
    }

    /** Cheap pre-filter for "this looks like a live track row but didn't
     *  parse" — the diag telemetry must not fill up with log noise, but must
     *  not miss an unknown row layout either. Tuned against the noise the
     *  phone actually shipped: v20's "Blocked in write: no" and port-state
     *  table, and v22's effect-client lines ("18219 0 yes yes 0 0"). A real
     *  row carries a pid/uid client (the Pixel pads it as `7585/`) or a
     *  hex stream flag (`0x…`) next to an Active column. */
    internal fun looksLikeTrackRow(line: String): Boolean {
        val s = line.trim()
        if (s.isEmpty() || s.startsWith("-")) return false
        if (s.contains("AT::") || s.contains("piid:") || s.contains("AudioPlaybackConfiguration")) {
            return false
        }
        if (TIMESTAMP.containsMatchIn(s)) return false
        val t = s.split(Regex("""\s+"""))
        if (t.size < 5) return false
        // `7585/` (padded) and `2199/10165` (compact) are both clients.
        val hasClient = t.any { it.matches(Regex("""\d+/\d*""")) }
        if (hasClient) return true
        val hasActive = t.any { it == "yes" || it == "no" }
        val hasFlag = t.any { it.startsWith("0x") }
        return hasActive && hasFlag
    }

    private const val UNPARSED_ROW_CAP = 8
    private const val UNPARSED_ROW_LEN = 160
    private val TIMESTAMP = Regex("""\d\d-\d\d \d\d:\d\d:\d\d""")
    private val FLAG_NAMES = Regex("""flags 0x[0-9a-fA-F]+ \(([^)]*)\)""")

    /** (name, type number, type name) plus the block body, in dump order. */
    private fun splitThreadBlocks(dump: String): List<Pair<Triple<String, Int, String>, String>> {
        val header = Regex(
            """Output thread \S+?, name (\S+?), tid \d+, type (\d+)(?: \(([^)]*)\))?""",
        )
        val out = mutableListOf<Pair<Triple<String, Int, String>, String>>()
        val matches = header.findAll(dump).toList()
        for ((i, m) in matches.withIndex()) {
            val start = m.range.last + 1
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else dump.length
            val typeNum = m.groupValues[2].toIntOrNull() ?: 0
            val typeName = m.groupValues[3].ifEmpty { if (typeNum == 0) "MIXER" else "" }
            out += Triple(m.groupValues[1], typeNum, typeName) to dump.substring(start, end)
        }
        return out
    }

    /**
     * One live track-table row, or null.
     *
     * Column order differs, and the Pixel pads `pid/uid` so the slash and
     * the uid are separate tokens (`7585/  10164`). The session is the
     * token AFTER the uid — v22 read the uid itself as the session, which
     * is why every phone decision was `no_usage_evidence`.
     *
     *   AVD:    "74 yes 5558 345 …"              Id Active Client Session
     *   Pixel:  "S 104 no 7585/ 10164 1937 …"    Type Id Active pid/ uid Session
     *   Pixel:  "yes 90 2199/10165 473 …"        Active Id pid/uid Session
     *   MMAP:   "yes 408 15836/ 10185 5585 …"    Active Id pid/ uid Session
     *
     * Historical rows ("Local log:", `AT::add`) carry a timestamp or an
     * `AT::` marker and fail the shape.
     */
    internal fun parseTrackRow(line: String): Track? {
        val s = line.trim()
        if (s.isEmpty() || s.startsWith("-")) return null
        if (s.contains("AT::") || TIMESTAMP.containsMatchIn(s)) return null
        val t = s.split(Regex("""\s+"""))
        if (t.isEmpty()) return null
        // Optional leading type letter (S / T). Not a pid, not yes/no.
        var i = 0
        if (t[i].length <= 2 && !t[i].contains('/') && t[i].toIntOrNull() == null &&
            t[i] != "yes" && t[i] != "no"
        ) {
            i++
        }
        if (i >= t.size) return null
        val active: Boolean
        val clientAt: Int
        if (t[i] == "yes" || t[i] == "no") {
            active = t[i] == "yes"
            clientAt = i + 2 // skip the Id column
        } else if (i + 1 < t.size && (t[i + 1] == "yes" || t[i + 1] == "no") &&
            t[i].toIntOrNull() != null
        ) {
            active = t[i + 1] == "yes"
            clientAt = i + 2
        } else {
            return null
        }
        if (clientAt >= t.size) return null
        val clientTok = t[clientAt]
        val pid: Int
        val uid: Int
        val sessionAt: Int
        if (clientTok.contains('/')) {
            pid = clientTok.substringBefore('/').toIntOrNull() ?: return null
            val after = clientTok.substringAfter('/')
            if (after.isNotEmpty()) {
                uid = after.toIntOrNull() ?: return null
                sessionAt = clientAt + 1
            } else {
                uid = t.getOrNull(clientAt + 1)?.toIntOrNull() ?: return null
                sessionAt = clientAt + 2
            }
        } else {
            pid = clientTok.toIntOrNull() ?: return null
            uid = 0
            sessionAt = clientAt + 1
        }
        if (pid <= 0) return null
        val session = t.getOrNull(sessionAt)?.toIntOrNull() ?: return null
        if (session < 0) return null
        return Track(session, pid, uid, active)
    }
}
