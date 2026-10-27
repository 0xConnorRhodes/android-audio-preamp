package com.connor.audiopreamp.telemetry

import android.content.Context
import android.util.Log
import com.connor.audiopreamp.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Best-effort telemetry + crash reporting into `telemetry-audio_preamp_android`.
 *
 * [event] only enqueues on the caller; JSON + CouchDB `_bulk_docs` run on a
 * dedicated thread (see apps/android/learnings/telemetry-batch-and-ui-thread.md
 * — never post from the UI thread or steal Dispatchers.IO).
 *
 * Purpose here is specifically on-device debugging of "the preamp has no
 * effect with headphone X": effect health, audio-route snapshots, and
 * filtered `dumpsys media.audio_flinger` excerpts land as events, so a
 * Bluetooth-only failure reproducible away from adb still leaves evidence.
 */
object Telemetry {
    private const val TAG = "Telemetry"
    const val DB_NAME = "telemetry-audio_preamp_android"
    private const val CRASH_FILE = "last_crash.json"
    private const val COALESCE_MS = 75L
    private const val MAX_BATCH = 64
    private const val EMPTY_BODY = ""
    private val JSON = "application/json; charset=utf-8".toMediaType()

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

    private var endpoint: String? = null
    private var authHeader: String = ""
    private var device: String = "unknown"
    private var sourceHash: String = BuildConfig.SOURCE_HASH
    private var session: String = newId()
    private var filesDir: File? = null

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 2
                    maxRequestsPerHost = 2
                },
            )
            .build()
    }

    fun init(context: Context) {
        filesDir = context.filesDir
        endpoint = "${BuildConfig.COUCH_URL.trimEnd('/')}/$DB_NAME"
        authHeader = Credentials.basic(BuildConfig.COUCH_USER, BuildConfig.COUCH_PASSWORD)
        device = "${android.os.Build.MANUFACTURER}-${android.os.Build.MODEL}"
        sourceHash = BuildConfig.SOURCE_HASH
        startWorker()
        ensureDb()
    }

    fun ensureDb() {
        scope.launch { ensureDbBlocking() }
    }

    fun event(type: String, payload: Map<String, Any?> = emptyMap()) {
        if (endpoint == null) return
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
        val payload = JSONObject().apply {
            put("thread", thread.name)
            put("exception", throwable.javaClass.name)
            put("message", throwable.message ?: "")
            put("stack", throwable.stackTraceToString())
        }
        val doc = baseDoc("crash", Instant.now().toString(), payload).apply {
            put("_id", "crash-${System.currentTimeMillis()}-${newId()}")
        }
        runCatching {
            val f = File(filesDir, CRASH_FILE)
            f.parentFile?.mkdirs()
            f.writeText(doc.toString())
        }
        val ep = endpoint
        if (ep != null) {
            val id = doc.optString("_id")
            runCatching { putDoc("$ep/${enc(id)}", doc) }
        }
        Log.e(TAG, "crash on ${thread.name}: $throwable")
    }

    fun flushPendingCrash() {
        val ep = endpoint ?: return
        val dir = filesDir ?: return
        scope.launch {
            val f = File(dir, CRASH_FILE)
            if (!f.exists()) return@launch
            runCatching {
                val doc = JSONObject(f.readText())
                val id = doc.optString("_id", "crash-${newId()}")
                putDoc("$ep/${enc(id)}", doc)
            }
            runCatching { f.delete() }
        }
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
        val ep = endpoint ?: return
        while (true) {
            val batch = ArrayList<PendingEvent>(MAX_BATCH)
            while (batch.size < MAX_BATCH) {
                val next = queue.poll() ?: break
                batch.add(next)
            }
            if (batch.isEmpty()) return
            if (!postBulk(ep, batch)) {
                for (e in batch) post(ep, docFrom(e))
            }
        }
    }

    private fun ensureDbBlocking() {
        val ep = endpoint ?: return
        runCatching {
            val req = Request.Builder().url(ep)
                .header("Authorization", authHeader)
                .put(EMPTY_BODY.toRequestBody(JSON))
                .build()
            client.newCall(req).execute().close()
        }
    }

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

    private fun postBulk(urlBase: String, batch: List<PendingEvent>): Boolean {
        val docs = JSONArray()
        for (e in batch) docs.put(docFrom(e))
        val body = JSONObject().put("docs", docs)
        var code = httpPost("$urlBase/_bulk_docs", body) ?: return false
        if (code == 404) {
            ensureDbBlocking()
            code = httpPost("$urlBase/_bulk_docs", body) ?: return false
        }
        return code in 200..299
    }

    private fun post(url: String, doc: JSONObject) {
        var code = httpPost(url, doc) ?: return
        if (code == 404) {
            ensureDbBlocking()
            httpPost(url, doc)
        }
    }

    private fun httpPost(url: String, doc: JSONObject): Int? = runCatching {
        val req = Request.Builder().url(url)
            .header("Authorization", authHeader)
            .header("Content-Type", "application/json; charset=utf-8")
            .post(doc.toString().toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { it.code }
    }.getOrNull()

    private fun putDoc(url: String, doc: JSONObject) {
        runCatching {
            val req = Request.Builder().url(url)
                .header("Authorization", authHeader)
                .header("Content-Type", "application/json; charset=utf-8")
                .put(doc.toString().toRequestBody(JSON))
                .build()
            client.newCall(req).execute().close()
        }
    }

    private fun newId(): String {
        val bytes = ByteArray(8)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    private data class PendingEvent(
        val type: String,
        val payload: Map<String, Any?>,
        val ts: String,
    )
}
