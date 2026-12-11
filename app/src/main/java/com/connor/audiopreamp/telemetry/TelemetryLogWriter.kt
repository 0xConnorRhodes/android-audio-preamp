package com.connor.audiopreamp.telemetry

import java.io.File

/**
 * Appends event lines to `events.jsonl` in [dir], rotating to
 * `events.1.jsonl`. At most two files ever exist: when the current file
 * would grow past [maxFileBytes], the rotated file is deleted, the
 * current file becomes the rotated one, and a fresh current file starts.
 * Total on-disk size therefore stays under roughly 2 x [maxFileBytes]
 * (plus one oversized batch, if a single batch alone exceeds the cap).
 *
 * All entry points are synchronized. Callers batch lines and call from a
 * background thread; there is no fsync per event.
 */
class TelemetryLogWriter(
    private val dir: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
) {
    private val current: File get() = File(dir, CURRENT_NAME)
    private val rotated: File get() = File(dir, ROTATED_NAME)

    @Synchronized
    fun append(lines: List<String>) {
        if (lines.isEmpty()) return
        dir.mkdirs()
        val batchBytes = lines.sumOf { it.toByteArray(Charsets.UTF_8).size + 1L }
        val cur = current
        if (cur.exists() && cur.length() > 0 && cur.length() + batchBytes > maxFileBytes) {
            rotate()
        }
        cur.appendText(lines.joinToString(separator = "\n", postfix = "\n"), Charsets.UTF_8)
    }

    @Synchronized
    fun totalBytes(): Long =
        listOf(current, rotated).sumOf { if (it.exists()) it.length() else 0L }

    private fun rotate() {
        val old = rotated
        if (old.exists()) old.delete()
        current.renameTo(old)
    }

    companion object {
        const val CURRENT_NAME = "events.jsonl"
        const val ROTATED_NAME = "events.1.jsonl"
        const val DEFAULT_MAX_FILE_BYTES = 5_000_000L
    }
}
