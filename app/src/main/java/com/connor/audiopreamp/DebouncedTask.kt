package com.connor.audiopreamp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Cancel-and-relaunch debounce with ATOMIC scheduling.
 *
 * The naive `job?.cancel(); job = scope.launch { … }` is two statements on
 * shared state: concurrent callers can both observe the same old job, both
 * cancel it, and both launch. The phone's AudioDeviceCallback fires in
 * pairs microseconds apart (one callback per device type) and the controller
 * relaunched each from a shared multi-threaded dispatcher — both jobs
 * survived and fired 1.5 s later 53 ms apart, running two concurrent
 * engine swaps and orphaning one (the BT-switch silence bug). The
 * synchronized block makes cancel+launch one step, so the second caller
 * always sees (and cancels) the first caller's job.
 */
class DebouncedTask(
    private val scope: CoroutineScope,
    private val delayMs: Long,
    private val task: suspend (arg: String) -> Unit,
) {
    private val lock = Any()
    private var job: Job? = null

    fun schedule(arg: String) {
        synchronized(lock) {
            job?.cancel()
            job = scope.launch {
                delay(delayMs)
                task(arg)
            }
        }
    }

    /** Drop any pending run without executing it. */
    fun cancel() {
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }
}
