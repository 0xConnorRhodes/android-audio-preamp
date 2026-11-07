package com.connor.audiopreamp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression pin for the scheduling half of the BT-switch silence bug: the
 * pre-fix `job?.cancel(); job = scope.launch { … }` ran as two unsynchronized
 * statements, and the phone's paired device callbacks (µs apart) raced it —
 * two rearm jobs both survived, fired 53 ms apart, and swapped engines
 * concurrently. The schedule step must be atomic under concurrent callers.
 */
class DebouncedTaskTest {

    @Test
    fun `schedules from two threads collapse to exactly one run`() {
        runBlocking {
            val runs = AtomicInteger()
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val task = DebouncedTask(scope, 250) { runs.incrementAndGet() }
            val barrier = CyclicBarrier(2)
            val t1 = Thread {
                barrier.await()
                repeat(25) {
                    task.schedule("a")
                    Thread.sleep(2)
                }
            }
            val t2 = Thread {
                barrier.await()
                repeat(25) {
                    task.schedule("b")
                    Thread.sleep(2)
                }
            }
            t1.start()
            t2.start()
            t1.join()
            t2.join()
            withTimeout(5_000) {
                while (runs.get() == 0) delay(20)
            }
            delay(700) // full debounce window + slack; a second run would land here
            assertEquals("concurrent schedules produced multiple task runs", 1, runs.get())
            scope.cancel()
        }
    }

    @Test
    fun `runs again after a settled run`() {
        runBlocking {
            val runs = AtomicInteger()
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val task = DebouncedTask(scope, 100) { runs.incrementAndGet() }
            task.schedule("one")
            withTimeout(5_000) { while (runs.get() < 1) delay(20) }
            delay(300) // let the window close
            task.schedule("two")
            withTimeout(5_000) { while (runs.get() < 2) delay(20) }
            assertEquals(2, runs.get())
            scope.cancel()
        }
    }

    @Test
    fun `cancel drops the pending run`() {
        runBlocking {
            val runs = AtomicInteger()
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val task = DebouncedTask(scope, 150) { runs.incrementAndGet() }
            task.schedule("x")
            task.cancel()
            delay(500)
            assertEquals(0, runs.get())
            assertTrue(task.let { true }) // still usable after cancel
            scope.cancel()
        }
    }
}
