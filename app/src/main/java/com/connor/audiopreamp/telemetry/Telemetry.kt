package com.connor.audiopreamp.telemetry

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.connor.audiopreamp.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local-only logging: diagnostic events and the crash record, written to
 * files in the app's private storage. Nothing is ever sent anywhere by
 * this code; there is no network path in it at all. The files exist so a
 * Bluetooth-only failure reproducible away from adb still leaves evidence
 * on the device for manual retrieval.
 *
 * Everything this object writes is gated by the user's logging toggle
 * (SharedPreferences "preamp", key "loggingEnabled", default OFF). While
 * the toggle is off, [event] is a no-op and [reportCrash] writes nothing:
 * no events file, no crash file, nothing on disk from this code.
 *
 * [event] only enqueues on the caller; JSON + file appends run on a
 * dedicated thread (see the fleet learning telemetry-batch-and-ui-thread:
 * never write from the UI thread or steal Dispatchers.IO). Writes are
 * batched by [TelemetryLogWriter], which rotates the events file at
 * about 5 MB and keeps at most two files.
 */
object Telemetry {
    private const val TAG = "Telemetry"
    private const val CRASH_FILE = "last_crash.json"
    private const val COALESCE_MS = 75L
    private const val MAX_BATCH = 64

    const val PREFS_NAME = "preamp"
    const val KEY_LOGGING_ENABLED = "loggingEnabled"

    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "telemetry").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val rng = SecureRandom()
    private val queue = ConcurrentLinkedQueue<PendingEvent>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val workerStarted = AtomicBoolean(false)

    @Volatile
    private var enabled = false
    private var device: String = "unknown"
    private var sourceHash: String = "dev"
    private var session: String = newId()
    private var filesDir: File? = null
    private var writer: TelemetryLogWriter? = null

    fun init(context: Context) {
        filesDir = context.filesDir
        device = "${Build.MANUFACTURER}-${Build.MODEL}"
        sourceHash = BuildConfig.SOURCE_HASH
        writer = TelemetryLogWriter(File(context.filesDir, "telemetry"))
        enabled = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOGGING_ENABLED, false)
        startWorker()
    }

    /** Flip the gate live (the settings toggle). The caller persists the
     *  value to SharedPreferences; [init] re-reads it on the next start. */
    fun setLoggingEnabled(on: Boolean) {
        enabled = on
    }

    fun isLoggingEnabled(): Boolean = enabled

    fun event(type: String, payload: Map<String, Any?> = emptyMap()) {
        if (!enabled) return
        queue.add(
            PendingEvent(
                type = type,
                payload = if (payload.isEmpty()) emptyMap() else HashMap(payload),
                ts = Instant.now().toString(),
            ),
        )
        wake.trySend(Unit)
    }

    fun reportCrash(thread: Thread, throwable: Throwable) {
        if (enabled) {
            val payload = JSONObject().apply {
                put("thread", thread.name)
                put("exception", throwable.javaClass.name)
                put("message", throwable.message ?: "")
                put("stack", throwable.stackTraceToString())
            }
            val doc = baseDoc("crash", Instant.now().toString(), payload)
            runCatching {
                val dir = filesDir ?: return@runCatching
                val f = File(dir, CRASH_FILE)
                f.parentFile?.mkdirs()
                f.writeText(doc.toString())
            }
        }
        Log.e(TAG, "crash on ${thread.name}: $throwable")
    }

    private fun startWorker() {
        if (!workerStarted.compareAndSet(false, true)) return
        scope.launch {
            for (signal in wake) {
                delay(COALESCE_MS)
                flushQueue()
            }
        }
    }

    private fun flushQueue() {
        val w = writer ?: return
        while (true) {
            val batch = ArrayList<PendingEvent>(MAX_BATCH)
            while (batch.size < MAX_BATCH) {
                val next = queue.poll() ?: break
                batch.add(next)
            }
            if (batch.isEmpty()) return
            runCatching { w.append(batch.map { docFrom(it).toString() }) }
        }
    }

    /** Drain the queue synchronously; for unit tests only. */
    @VisibleForTesting
    internal fun flushNow() = flushQueue()

    private fun docFrom(event: PendingEvent): JSONObject =
        baseDoc(event.type, event.ts, toJson(event.payload).takeIf { event.payload.isNotEmpty() })

    private fun baseDoc(type: String, ts: String, payloadJson: JSONObject?): JSONObject {
        val doc = JSONObject()
        if (payloadJson != null) doc.put("payload", payloadJson)
        doc.put("type", type)
        doc.put("device", device)
        doc.put("session", session)
        doc.put("ts", ts)
        doc.put("source_hash", sourceHash)
        return doc
    }

    private fun toJson(map: Map<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in map) {
            when (v) {
                null -> {}
                is Map<*, *> -> @Suppress("UNCHECKED_CAST") o.put(k, toJson(v as Map<String, Any?>))
                is List<*> -> o.put(k, JSONArray(v))
                is Number, is Boolean, is String -> o.put(k, v)
                else -> o.put(k, v.toString())
            }
        }
        return o
    }

    private fun newId(): String {
        val bytes = ByteArray(8)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private data class PendingEvent(
        val type: String,
        val payload: Map<String, Any?>,
        val ts: String,
    )
}
