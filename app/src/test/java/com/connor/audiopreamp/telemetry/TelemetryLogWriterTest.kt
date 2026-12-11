package com.connor.audiopreamp.telemetry

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class TelemetryLogWriterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun line(i: Int, pad: Int = 0): String =
        JSONObject().put("n", i).put("pad", "x".repeat(pad)).toString()

    @Test
    fun appendWritesWellFormedLines() {
        val dir = File(tmp.root, "telemetry")
        val writer = TelemetryLogWriter(dir)
        writer.append(listOf(line(1), line(2)))
        writer.append(listOf(line(3)))

        val f = File(dir, TelemetryLogWriter.CURRENT_NAME)
        assertTrue(f.exists())
        val lines = f.readLines()
        assertEquals(3, lines.size)
        lines.forEachIndexed { idx, l ->
            assertEquals(idx + 1, JSONObject(l).getInt("n"))
        }
        assertFalse(File(dir, TelemetryLogWriter.ROTATED_NAME).exists())
    }

    @Test
    fun appendEmptyIsNoOp() {
        val dir = File(tmp.root, "telemetry")
        TelemetryLogWriter(dir).append(emptyList())
        assertFalse(File(dir, TelemetryLogWriter.CURRENT_NAME).exists())
    }

    @Test
    fun rotationCapsTotalSizeAndDropsOldest() {
        val dir = File(tmp.root, "telemetry")
        val cap = 200L
        val writer = TelemetryLogWriter(dir, maxFileBytes = cap)
        // ~62 bytes per line; 40 lines is ~2.5 KB against a 200-byte cap.
        repeat(40) { writer.append(listOf(line(it, pad = 40))) }

        val names = dir.list()?.toList() ?: emptyList()
        assertTrue(names.all { it == TelemetryLogWriter.CURRENT_NAME || it == TelemetryLogWriter.ROTATED_NAME })
        // Each file holds at most the cap plus one single-line batch.
        assertTrue(writer.totalBytes() <= 2 * (cap + 64))
        val allText = names.joinToString("\n") { File(dir, it).readText() }
        assertFalse("oldest lines rotated out", allText.contains("\"n\":0"))
        val currentLines = File(dir, TelemetryLogWriter.CURRENT_NAME).readLines()
        assertEquals(39, JSONObject(currentLines.last()).getInt("n"))
    }
}
