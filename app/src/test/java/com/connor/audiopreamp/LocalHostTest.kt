package com.connor.audiopreamp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression pins for the BT-switch silence bug: apply / swapIn / reset /
 * disableForShizuku all mutate ONE engine slot. The pre-fix controller let
 * them race (rearm bypassed the apply mutex; the rearm scheduler's
 * cancel+launch was not atomic), two concurrent swaps both started from the
 * same old engine, and the loser's fresh engine leaked while still attached
 * to session 0 with its gain set — media passed two effects in series
 * (2 × -22 dB) and went silent.
 */
class LocalHostTest {

    private class FakeEngine : PreampEffect {
        override val describe = "Fake"
        var dialedGain = 0f
        var released = false
        override fun setGain(gainDb: Float) {
            dialedGain = gainDb
        }
        override fun health(): Map<String, Any?> =
            mapOf("engine" to describe, "enabled" to true, "hasControl" to true, "gain_db" to dialedGain)

        override fun applied(wantedDb: Float): Boolean =
            !released && kotlin.math.abs(dialedGain - wantedDb) < 0.05f

        override fun release() {
            released = true
        }
    }

    /** Counts engines that exist but were never released — the orphan set. */
    private class Factory {
        val created = mutableListOf<FakeEngine>()
        var failNext = false
        var delayMs = 0L

        fun create(): PreampEffect {
            if (delayMs > 0) Thread.sleep(delayMs) // widen the race window
            if (failNext) {
                failNext = false
                throw IllegalStateException("boom")
            }
            val e = FakeEngine()
            synchronized(created) { created.add(e) }
            return e
        }

        fun live(): List<FakeEngine> = synchronized(created) { created.filter { !it.released } }
    }

    @Test
    fun `apply creates once then reuses the same engine`() = runBlocking {
        val f = Factory()
        val host = LocalHost { f.create() }
        val r1 = host.apply(-22f, forceShizuku = false)
        assertTrue(r1 is LocalHost.Outcome.Ok)
        assertTrue((r1 as LocalHost.Outcome.Ok).created)
        val r2 = host.apply(-6f, forceShizuku = false)
        r2 as LocalHost.Outcome.Ok
        assertFalse(r2.created)
        assertEquals(1, f.live().size)
        assertEquals(-6f, f.live()[0].dialedGain)
    }

    @Test
    fun `create failure marks host failed until reset`() = runBlocking {
        val f = Factory()
        f.failNext = true
        val host = LocalHost { f.create() }
        assertTrue(host.apply(-22f, false) is LocalHost.Outcome.Error)
        assertTrue(host.apply(-22f, false) is LocalHost.Outcome.Skipped)
        assertEquals(0, f.live().size)
        host.reset()
        val r = host.apply(-22f, false)
        assertTrue(r is LocalHost.Outcome.Ok)
        assertEquals(1, f.live().size)
    }

    @Test
    fun `swapIn replaces the engine and releases the old one`() = runBlocking {
        val f = Factory()
        val host = LocalHost { f.create() }
        host.apply(-22f, false)
        val fresh = host.swapIn(-22f)
        assertTrue(fresh != null)
        assertEquals(1, f.live().size)
        assertTrue(f.live()[0] === fresh)
        assertTrue(host.peek() === fresh)
    }

    @Test
    fun `swapIn with no engine returns null`() = runBlocking {
        val f = Factory()
        val host = LocalHost { f.create() }
        assertNull(host.swapIn(-22f))
        assertEquals(0, f.created.size)
    }

    @Test
    fun `disableForShizuku releases and blocks until reset`() = runBlocking {
        val f = Factory()
        val host = LocalHost { f.create() }
        host.apply(-22f, false)
        host.disableForShizuku()
        assertEquals(0, f.live().size)
        assertTrue(host.apply(-22f, false) is LocalHost.Outcome.Skipped)
        host.reset()
        assertTrue(host.apply(-22f, false) is LocalHost.Outcome.Ok)
    }

    @Test
    fun `concurrent apply swap and reset never orphan engines`() = runBlocking {
        val f = Factory()
        f.delayMs = 1 // hold the lock during create so contenders pile up
        val host = LocalHost { f.create() }
        val jobs = mutableListOf<Job>()
        repeat(32) { i ->
            jobs += launch(Dispatchers.Default) {
                delay((i % 5).toLong()) // desynchronize
                when (i % 4) {
                    0 -> host.apply(-22f, false)
                    1 -> host.swapIn(-22f)
                    2 -> host.reset()
                    else -> host.apply(-22f, false)
                }
            }
        }
        jobs.forEach { it.join() }
        // The slot ends with exactly ONE live engine — no orphans still
        // attached to session 0. The pre-fix code left several here.
        host.apply(-22f, false)
        val live = f.live()
        assertEquals("orphan engines leaked onto session 0", 1, live.size)
        assertTrue(live[0].applied(-22f))
    }
}
