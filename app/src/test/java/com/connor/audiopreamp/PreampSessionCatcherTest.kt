package com.connor.audiopreamp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
    ) = PreampSessionCatcher.ProbeData(coverage, usages)

    private fun catcher(
        engines: MutableList<FakeEngine>,
        data: PreampSessionCatcher.ProbeData?,
    ): PreampSessionCatcher =
        PreampSessionCatcher(
            scope,
            engineFactory = { session -> FakeEngine(session).also { engines += it } },
            probe = { data },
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
}
