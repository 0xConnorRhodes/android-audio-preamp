package com.connor.audiopreamp.telemetry

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class TelemetryTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val eventsFile: File get() = File(context.filesDir, "telemetry/events.jsonl")
    private val crashFile: File get() = File(context.filesDir, "last_crash.json")

    @Before
    fun setUp() {
        context.getSharedPreferences(Telemetry.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(context.filesDir, "telemetry").deleteRecursively()
        crashFile.delete()
    }

    private fun setToggle(on: Boolean) {
        context.getSharedPreferences(Telemetry.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(Telemetry.KEY_LOGGING_ENABLED, on).commit()
    }

    @Test
    fun toggleOffByDefaultWritesNothing() {
        Telemetry.init(context)
        assertFalse(Telemetry.isLoggingEnabled())

        Telemetry.event("evt", mapOf("a" to 1))
        Telemetry.flushNow()
        assertFalse(eventsFile.exists())

        Telemetry.reportCrash(Thread.currentThread(), RuntimeException("boom"))
        assertFalse(crashFile.exists())
    }

    @Test
    fun toggleOnWritesJsonlEventsAndCrashFile() {
        setToggle(true)
        Telemetry.init(context)
        assertTrue(Telemetry.isLoggingEnabled())

        Telemetry.event("evt_on", mapOf("k" to "v"))
        Telemetry.flushNow()
        assertTrue(eventsFile.exists())
        val lines = eventsFile.readLines()
        assertEquals(1, lines.size)
        val doc = JSONObject(lines[0])
        assertEquals("evt_on", doc.getString("type"))
        assertEquals("v", doc.getJSONObject("payload").getString("k"))

        Telemetry.reportCrash(Thread.currentThread(), RuntimeException("boom"))
        assertTrue(crashFile.exists())
        val crash = JSONObject(crashFile.readText())
        assertEquals("crash", crash.getString("type"))
        assertEquals(
            "java.lang.RuntimeException",
            crash.getJSONObject("payload").getString("exception"),
        )
    }

    @Test
    fun liveToggleFlipStartsWriting() {
        Telemetry.init(context)
        Telemetry.setLoggingEnabled(true)
        Telemetry.event("after_flip")
        Telemetry.flushNow()
        assertTrue(eventsFile.exists())
        assertEquals("after_flip", JSONObject(eventsFile.readLines()[0]).getString("type"))
    }
}
