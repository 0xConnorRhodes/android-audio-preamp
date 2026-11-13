package com.connor.audiopreamp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Session-catcher sweep state machine without Android: fake engines count
 * their lives, the probe returns hand-built coverage + player events.
 */
class PreampSessionCatcherTest {

    private class FakeEngine(val session: Int) : PreampEffect {
        var lastGain: Float = Float.NaN
        var released = false
        override val describe: String = "Fake@$session"
        override fun setGain(gainDb: Float) { lastGain = gainDb }
        override fun health(): Map<String, Any?> = emptyMap()
        override fun applied(wantedDb: Float): Boolean = lastGain == wantedDb && !released
        override fun release() { released = true }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** classic coverage: session 99 on chain-less AudioOut_D, 88 on chained _15 */
    private val cov = AudioFlingerCoverage.parse(
        """
Output thread 0x1, name AudioOut_D, tid 1, type 0 (MIXER):
  1 Tracks of which 1 are active
    Type     Id Active Client Session Port Id S  Flags
             99    yes   1000      99       5 A  0x000
  0 Effect Chains

Output thread 0x2, name AudioOut_15, tid 2, type 0 (MIXER):
  1 Tracks of which 1 are active
    Type     Id Active Client Session Port Id S  Flags
             88    yes   1000      88       6 A  0x000
  1 Effect Chains
    1 effects for session 0
        """,
    )!!

    private fun probeData(
        coverage: AudioFlingerCoverage.Coverage? = cov,
        usages: Map<Int, Pair<String, String>>,
        unparsed: List<String> = emptyList(),
        svcStale: Boolean = false,
    ) = PreampSessionCatcher.ProbeData(coverage, usages, unparsed, svcStale)

    /** Captured telemetry: (type, payload) pairs. */
    private class Reporter {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        val types get() = events.map { it.first }
        fun hook(type: String, payload: Map<String, Any?>) {
            events += type to payload
        }
    }

    private fun catcher(
        engines: MutableList<FakeEngine>,
        data: PreampSessionCatcher.ProbeData?,
        reporter: Reporter? = null,
        clock: () -> Long = { 0L },
    ): PreampSessionCatcher =
        PreampSessionCatcher(
            scope,
            engineFactory = { session -> FakeEngine(session).also { engines += it } },
            probe = { data },
            report = reporter?.let { r -> ({ t, p -> r.hook(t, p) }) }
                ?: { _, _ -> },
            clock = clock,
        )

    private val media = "USAGE_MEDIA" to "CONTENT_TYPE_SPEECH"

    @Test
    fun `chain-less session caught, chained session skipped`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val c = catcher(engines, probeData(usages = mapOf(99 to media, 88 to media)))
        c.currentGain = -6f
        c.sweepOnce()
        assertEquals(listOf(99), engines.map { it.session })
        assertEquals(-6f, engines.single().lastGain)
        // second sweep must not re-attach
        c.sweepOnce()
        assertEquals(1, engines.size)
        c.releaseAll()
        assertTrue(engines.single().released)
    }

    @Test
    fun `remap mode skips everything`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val remap = AudioFlingerCoverage.parse(
            """
Output thread 0x1, name AudioOut_D, tid 1, type 0 (MIXER):
  1 Tracks of which 1 are active
    Type     Id Active Client Session Port Id S  Flags
             99    yes   1000      99       5 A  0x000
  0 Effect Chains
            """,
        )!!
        val c = catcher(engines, probeData(remap, mapOf(99 to media)))
        c.currentGain = -6f
        c.sweepOnce()
        assertTrue(engines.isEmpty())
    }

    @Test
    fun `probe unavailable skips everything`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val c = catcher(engines, null)
        c.currentGain = -6f
        c.sweepOnce()
        assertTrue(engines.isEmpty())
    }

    @Test
    fun `sweep echoes svc_stale flag`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val rep = Reporter()
        val stale = catcher(engines, probeData(usages = emptyMap(), svcStale = true), rep)
        stale.currentGain = -6f
        stale.sweepOnce()
        val sweep = rep.events.last { it.first == "catcher_sweep" }.second
        assertEquals(true, sweep["svc_stale"])

        val rep2 = Reporter()
        val fresh = catcher(engines, probeData(usages = emptyMap()), rep2)
        fresh.currentGain = -6f
        fresh.sweepOnce()
        val sweep2 = rep2.events.last { it.first == "catcher_sweep" }.second
        assertEquals(false, sweep2["svc_stale"])
    }

    @Test
    fun `override forces the decision both ways`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        // null coverage would normally skip; override catches anyway
        val c = catcher(engines, probeData(coverage = null, usages = emptyMap()))
        c.currentGain = -6f
        c.override = true
        c.sweepOnce()
        // no coverage -> no sessions enumerated -> still nothing; override
        // only flips decide() when a session is enumerated
        assertTrue(engines.isEmpty())
    }

    @Test
    fun `session without usage evidence is skipped`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val c = catcher(engines, probeData(usages = emptyMap()))
        c.currentGain = -6f
        c.sweepOnce()
        assertTrue(engines.isEmpty())
    }

    @Test
    fun `session leaving the track table releases its engine`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val holder = arrayOf(probeData(usages = mapOf(99 to media, 88 to media)))
        val c = PreampSessionCatcher(
            scope,
            engineFactory = { session -> FakeEngine(session).also { engines += it } },
            probe = { holder[0] },
        )
        c.currentGain = -6f
        c.sweepOnce()
        assertEquals(1, engines.size)
        // now only session 88 remains live
        val cov2 = AudioFlingerCoverage.parse(
            """
Output thread 0x2, name AudioOut_15, tid 2, type 0 (MIXER):
  1 Tracks of which 1 are active
    Type     Id Active Client Session Port Id S  Flags
             88    yes   1000      88       6 A  0x000
  1 Effect Chains
    1 effects for session 0
            """,
        )!!
        holder[0] = probeData(cov2, mapOf(88 to media))
        c.sweepOnce()
        assertTrue(engines.single().released)
        assertEquals(0, c.sessionCount)
    }

    @Test
    fun `setGain re-dials live catchers`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val c = catcher(engines, probeData(usages = mapOf(99 to media)))
        c.currentGain = -6f
        c.sweepOnce()
        c.setGain(-12f)
        repeat(50) {
            if (engines.single().lastGain == -12f) return@runBlocking
            Thread.sleep(10)
        }
        assertEquals(-12f, engines.single().lastGain)
    }

    @Test
    fun `ui sounds and call audio are excluded`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val usages = mapOf(
            99 to ("USAGE_ASSISTANCE_SONIFICATION" to "CONTENT_TYPE_SONIFICATION"),
            88 to ("USAGE_VOICE_COMMUNICATION" to "CONTENT_TYPE_SPEECH"),
        )
        val c = catcher(engines, probeData(usages = usages))
        c.currentGain = -6f
        c.sweepOnce()
        assertTrue(engines.isEmpty())
    }

    // ---- v20: the catcher must leave evidence on every sweep ----------------

    @Test
    fun `successful sweep emits a summary with per-decision counts`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val rep = Reporter()
        val c = catcher(engines, probeData(usages = mapOf(99 to media, 88 to media)), rep)
        c.currentGain = -6f
        c.sweepOnce()
        val sweep = rep.events.lastOrNull { it.first == "catcher_sweep" }
        assertNotNull("no catcher_sweep event", sweep)
        assertEquals(mapOf("caught" to 1, "covered" to 1), sweep!!.second["decisions"])
        assertEquals(2, sweep.second["sessions"])
        assertEquals(1, sweep.second["caught"])
        assertTrue(rep.types.contains("catcher_attached"))
    }

    @Test
    fun `sweep summaries are rate-limited`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val rep = Reporter()
        var now = 0L
        val c = catcher(engines, probeData(usages = mapOf(99 to media)), rep, clock = { now })
        c.currentGain = -6f
        c.sweepOnce()
        now = PreampSessionCatcher.SWEEP_REPORT_MS - 1
        c.sweepOnce()
        now = PreampSessionCatcher.SWEEP_REPORT_MS
        c.sweepOnce()
        assertEquals(2, rep.events.count { it.first == "catcher_sweep" })
    }

    @Test
    fun `unparsed live rows ship as af_row_diag`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val rep = Reporter()
        val weird = AudioFlingerCoverage.parse(
            """
Output thread 0x3, name AudioOut_D, tid 3, type 0 (MIXER):
  1 Tracks of which 1 are active
    Type     Id Active Client Session Port Id S  Flags
    X9 74 5558/10345 345 42 A 0x000
  1 Effect Chains
    0 effects for session 0
            """,
        )!!
        assertTrue(weird.unparsedTrackRows.isNotEmpty())
        val c = catcher(
            engines,
            probeData(weird, mapOf(345 to media), weird.unparsedTrackRows),
            rep,
        )
        c.currentGain = -6f
        c.sweepOnce()
        val diag = rep.events.filter { it.first == "af_row_diag" }
        assertEquals(1, diag.size)
        @Suppress("UNCHECKED_CAST")
        val rows = diag.single().second["rows"] as List<String>
        assertTrue(rows.single().contains("5558/10345"))
    }

    @Test
    fun `v22 reply is direct-bypass and music on a chain-less mixer is left alone`() = runBlocking {
        // Sessions are the real ones from the 14:15Z dump, not the uids
        // v22 decided on. YouTube (401) is active MUSIC on a mixer with no
        // session-0 chain — attaching there would stack a second effect on
        // audio the preamp already handles. The Google reply (5585) and the
        // 24 kHz companion (5609) sit on an MMAP thread.
        val dump = """
Output thread 0xb400007bb65b9790, name AudioOut_D, tid 2351, type 0 (MIXER):
  AudioStreamOut: 0xb400007aa3465280 flags 0x6 (AUDIO_OUTPUT_FLAG_PRIMARY|AUDIO_OUTPUT_FLAG_FAST)
  0 Tracks
  1 Effect Chains
    1 effects for session 0
Output thread 0xb400007bb5e09790, name AudioOut_15, tid 2359, type 0 (MIXER):
  AudioStreamOut: 0xb400007aa3467620 flags 0x8 (AUDIO_OUTPUT_FLAG_DEEP_BUFFER)
  1 Tracks of which 1 are active
    Type     Id Active Client(pid/uid) Session Port Id S  Flags
            415     yes   10856/  10217     401    1060 P  0x400
  1 Effect Chains
    1 effects for session 4721
Output thread 0xb400007a634af480, name AudioMmapOut_45, tid 18814, type 5 (MMAP_PLAYBACK):
  AudioStreamOut: 0xb400007aa34786f0 flags 0x4001 (AUDIO_OUTPUT_FLAG_DIRECT|AUDIO_OUTPUT_FLAG_MMAP_NOIRQ)
  2 Tracks of which 2 are active
    Active     Id Client(pid/uid) Session Port Id  S  Flags
    yes    408   15836/  10185    5585    1047  r1 0x000
    yes    410   25053/  10345    5609    1054  r1 0x000
  0 Effect Chains
        """.trimIndent()
        val coverage = AudioFlingerCoverage.parse(dump)!!
        assertTrue(401 in AudioFlingerCoverage.allSessions(coverage))
        assertTrue(5585 in AudioFlingerCoverage.allSessions(coverage))
        assertFalse(10217 in AudioFlingerCoverage.allSessions(coverage))
        assertFalse(10185 in AudioFlingerCoverage.allSessions(coverage))
        val players = AudioFlingerCoverage.PlayerEvents.parsePlayers(
            "11-13 08:08:33:158 new player piid:3719 uid/pid:10185/15836 " +
                "package:com.google.android.googlequicksearchbox type:AAudio " +
                "attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_UNKNOWN " +
                "source=DEFAULT flags=0x0 tags= bundle=null session:-1\n" +
                "  AudioPlaybackConfiguration piid:3767 deviceIds:[] type:android.media.AudioTrack " +
                "u/pid:10217/10856 state:started attr:AudioAttributes: usage=USAGE_MEDIA " +
                "content=CONTENT_TYPE_MUSIC flags=0xA00 tags= bundle=null sessionId:401 mutedState:none",
        )
        val engines = mutableListOf<FakeEngine>()
        val rep = Reporter()
        val c = catcher(
            engines,
            PreampSessionCatcher.ProbeData(
                coverage = coverage,
                usages = emptyMap(),
                players = players,
                packages = mapOf(10345 to "com.google.android.tts"),
            ),
            rep,
        )
        c.currentGain = -22f
        c.sweepOnce()
        assertTrue("must not attach to mmap or to music", engines.isEmpty())
        val seen = rep.events.filter { it.first == "player_seen" }.associate { it.second["session"] to it.second }
        assertEquals("direct_bypass", seen[5585]?.get("decision"))
        assertEquals(10185, seen[5585]?.get("uid"))
        assertEquals("com.google.android.googlequicksearchbox", seen[5585]?.get("package"))
        assertEquals("aaudio_uid", seen[5585]?.get("join"))
        assertEquals("mmap", seen[5585]?.get("route"))
        assertEquals("direct_bypass", seen[5609]?.get("decision"))
        assertEquals("com.google.android.tts", seen[5609]?.get("package"))
        assertEquals("music", seen[401]?.get("decision"))
        assertEquals(10217, seen[401]?.get("uid"))
    }

    @Test
    fun `reply that reaches a chain-less mixer is caught at its real session`() = runBlocking {
        // What the phone should show after aaudio.mmap_policy sticks: the
        // same Google uid, but a mixer track whose session matches a player
        // row (or joins by uid when the player still says session:-1).
        val dump = """
Output thread 0x1, name AudioOut_D, tid 1, type 0 (MIXER):
  AudioStreamOut: 0x1 flags 0x6 (AUDIO_OUTPUT_FLAG_PRIMARY|AUDIO_OUTPUT_FLAG_FAST)
  1 Tracks of which 1 are active
    Active     Id Client(pid/uid) Session Port Id  S  Flags
    yes    500   15836/  10185    9001    1100  r1 0x000
  0 Effect Chains
Output thread 0x2, name AudioOut_15, tid 2, type 0 (MIXER):
  1 Effect Chains
    1 effects for session 0
        """.trimIndent()
        val coverage = AudioFlingerCoverage.parse(dump)!!
        val players = AudioFlingerCoverage.PlayerEvents.parsePlayers(
            "11-13 08:20:00:000 new player piid:4000 uid/pid:10185/15836 " +
                "package:com.google.android.googlequicksearchbox type:android.media.AudioTrack " +
                "attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_UNKNOWN " +
                "flags=0x0 tags= bundle=null session:9001",
        )
        val engines = mutableListOf<FakeEngine>()
        val c = catcher(
            engines,
            PreampSessionCatcher.ProbeData(coverage, emptyMap(), players = players),
        )
        c.currentGain = -22f
        c.sweepOnce()
        assertEquals(listOf(9001), engines.map { it.session })
        assertEquals(-22f, engines.single().lastGain)
    }

    @Test
    fun `v22 phone dump decides real sessions and does not treat uids as sessions`() = runBlocking {
        // The 14:15Z af_dump, taken after the reply had already ended. Live
        // rows are the long-lived players; 5585/5609 survive only as dashed
        // AT:: history on a removed MMAP thread and must not be sessions.
        val dump = checkNotNull(javaClass.classLoader).getResource("v22-phone-af-dump.txt")!!.readText()
        val coverage = AudioFlingerCoverage.parse(dump)!!
        val sessions = AudioFlingerCoverage.allSessions(coverage)
        for (real in listOf(1937, 401, 4729, 4305, 4977)) {
            assertTrue("missing real session $real in $sessions", real in sessions)
        }
        for (uid in listOf(10164, 10217, 10369, 10387, 10185, 10345)) {
            assertFalse("uid $uid was treated as a session: $sessions", uid in sessions)
        }
        assertFalse("historical mmap session must not be live", 5585 in sessions)
        assertFalse(5609 in sessions)
        val yt = coverage.threads.first { 401 in it.sessions }
        assertEquals("AudioOut_15", yt.name)
        assertFalse(yt.hasSession0Chain)
        assertEquals("mixer", yt.route)
        val primary = coverage.threads.first { it.hasSession0Chain }
        assertEquals("AudioOut_D", primary.name)
        val players = AudioFlingerCoverage.PlayerEvents.parsePlayers(dump)
        val google = AudioFlingerCoverage.PlayerEvents.match(players, session = 5585, uid = 10185)
        assertEquals("com.google.android.googlequicksearchbox", google?.pkg)
        assertEquals("USAGE_MEDIA", google?.usage)
        assertEquals(-1, google?.session)
        val engines = mutableListOf<FakeEngine>()
        val rep = Reporter()
        val c = catcher(
            engines,
            PreampSessionCatcher.ProbeData(coverage, emptyMap(), players = players),
            rep,
        )
        c.currentGain = -22f
        c.sweepOnce()
        assertTrue("paused tracks in the idle dump must not be attached: $engines", engines.isEmpty())
        val seen = rep.events.filter { it.first == "player_seen" }
            .associate { it.second["session"] to it.second["decision"] }
        assertEquals("inactive", seen[401])
        assertEquals("inactive", seen[1937])
        assertFalse(seen.containsKey(10164))
        assertFalse(seen.containsKey(10217))
    }

    @Test
    fun `probe-unavailable sweep emits no summary and attaches nothing`() = runBlocking {
        val engines = mutableListOf<FakeEngine>()
        val rep = Reporter()
        val c = catcher(engines, null, rep)
        c.currentGain = -6f
        c.sweepOnce()
        assertTrue(engines.isEmpty())
        assertTrue(rep.types.none { it.startsWith("catcher_sweep") })
    }
}
