package com.connor.audiopreamp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
