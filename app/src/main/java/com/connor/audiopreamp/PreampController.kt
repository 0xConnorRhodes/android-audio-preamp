package com.connor.audiopreamp

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import com.connor.audiopreamp.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume

/**
 * Owns the global preamp effect. Host chain (first that can insert a
 * session-0 effect wins):
 *
 *  1. **In-app** — effect created in our own process. No Shizuku, no root;
 *     works on ROMs that allow unprivileged output-mix attach.
 *  2. **Shizuku UserService** — effect created in a Shizuku-spawned process
 *     (shell uid) for ROMs that block unprivileged attach. Needs Shizuku
 *     running + permission.
 *
 * [PreampEngine.create] itself tries DynamicsProcessing, then
 * LoudnessEnhancer, in whichever process hosts it.
 *
 * Robustness against route changes (the "worked on earbuds, dead with the
 * Sony XM3" bug class): a session-0 effect belongs to an AudioFlinger output
 * thread, and a Bluetooth connect/disconnect can move media to a different
 * thread the effect isn't attached to. An [AudioRoutes] callback notices;
 * [rearm] attaches a fresh effect to the now-active thread and only then
 * releases the old one. Everything reports to telemetry so failures
 * reproducible only on the phone leave evidence.
 */
object PreampController {

    data class State(
        val shizukuRunning: Boolean = false,
        val permission: Boolean = false,
        /** "" = no live engine; "local/DynamicsProcessing", "shizuku". */
        val engine: String = "",
        /** Last status line ("active 3.5 dB (…)" / "error: …"). */
        val effect: String = "",
        /** True while the Shizuku-side death watchdog is armed. */
        val watchdog: Boolean = false,
        /** Engine self-reports enabled+in-control at the wanted gain.
         *  Null = no engine / unknown. False = attached but NOT applying —
         *  the "silently does nothing" case this tracks. */
        val effectApplied: Boolean? = null,
        /** Media routes to a hi-res Bluetooth sink (LDAC/LE) that bypasses
         *  the output mix — named device, or null. */
        val hdBypass: String? = null,
        /** We flipped the device's HD-codec preference off so the preamp
         *  can apply (restored when the preamp stops). */
        val hdDowngraded: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var appContext: Context? = null
    private var args: Shizuku.UserServiceArgs? = null
    private var conn: ServiceConnection? = null

    @Volatile private var bound: IPreampService? = null
    @Volatile private var wantedGainDb: Float? = null
    @Volatile private var forceShizuku = false

    /** Token handed to the Shizuku watchdog; its death == our process death. */
    private val heartbeat = Binder()

    private var localEngine: PreampEngine? = null
    private var localFailed = false
    private var localError: String = ""

    private var connecting = false
    private val waiters = mutableListOf<(IPreampService?) -> Unit>()

    /** A hung Shizuku bind must never wedge the controller. */
    private val connectTimeoutMs = 8_000L

    private var rearmJob: Job? = null
    private var lastApplyKey: String? = null
    private var dumpedThisActivation = false

    /** Serializes engine creation — activate() and the UI refresh loop can
     *  both call apply(); without this, two engines get attached to session 0
     *  concurrently and one leaks (double gain; telemetry caught it doing
     *  exactly that: engine_created LoudnessEnhancer + DynamicsProcessing
     *  30 ms apart). */
    private val applyMutex = Mutex()

    fun init(context: Context) {
        if (args != null) return // re-registering would duplicate callbacks
        appContext = context.applicationContext
        args = Shizuku.UserServiceArgs(
            ComponentName(context, PreampUserService::class.java),
        )
            .processNameSuffix("preamp")
            .version(12) // bumped: AIDL gain params are true dB (float)
        // Route changes (BT/wired/USB connect) both report routing evidence
        // and (debounced) re-arm the effect on the now-active output thread.
        AudioRoutes.register(context) { added, removed ->
            scope.launch { onRouteChanged(added, removed) }
        }
        Shizuku.addBinderReceivedListenerSticky { scope.launch { refresh() } }
        Shizuku.addBinderDeadListener {
            bound = null
            _state.update { it.copy(engine = "", effect = "", watchdog = false) }
        }
    }

    private fun shizukuRunning(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun permissionGranted(): Boolean = shizukuRunning() && runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Re-check Shizuku availability; heal a lost engine / unarmed watchdog. */
    suspend fun refresh() {
        val running = shizukuRunning()
        _state.update {
            it.copy(shizukuRunning = running, permission = running && permissionGranted())
        }
        val gain = wantedGainDb ?: return
        if (localEngine != null || bound != null) {
            // Engine alive — but the death watchdog may still be unarmed
            // (e.g. permission just granted, Shizuku just came up).
            if (gain < 0 && bound == null && permissionGranted()) armWatchdog(gain)
            return
        }
        apply(gain)
    }

    /** FGS started, or the user changed the gain while active.
     *  [gainDb] is the slider value in TRUE dB — passed to the effect
     *  engines as-is (DynamicsProcessing input gain is dB). Never convert
     *  it with PreampMath.toMillibels here: that's for LoudnessEnhancer
     *  target gain only, and routing it here is the v16 100x bug. */
    fun activate(gainDb: Float, forceShizukuHost: Boolean = false) {
        wantedGainDb = gainDb
        forceShizuku = forceShizukuHost
        dumpedThisActivation = false
        Telemetry.event(
            "activate",
            mapOf("gain_db" to gainDb, "force_shizuku" to forceShizukuHost),
        )
        scope.launch {
            if (forceShizukuHost) {
                localEngine?.let { runCatching { it.release() } }
                localEngine = null
                localFailed = true // stay off the local path while forced
            }
            apply(gainDb)
        }
    }

    /** True while attenuating — releasing the effect now would spike volume. */
    fun safetyActive(): Boolean = (wantedGainDb ?: 0f) < 0f

    /** Pause media via whichever host can (shell uid works; app-uid
     *  dispatchMediaKeyEvent is a silent no-op on modern Android).
     *  Synchronous — safe from crash handlers. */
    fun pauseMediaNow(context: Context, why: String) {
        val svc = bound
        if (svc != null && runCatching { svc.pause(); true }.getOrDefault(false)) {
            android.util.Log.w("PreampSafety", "pausing media via Shizuku ($why)")
            Telemetry.event("pause_media", mapOf("via" to "shizuku", "why" to why))
            return
        }
        Telemetry.event("pause_media", mapOf("via" to "local", "why" to why))
        MediaPause.pause(context, why)
    }

    /** FGS stopped / user disabled: release the effect everywhere. */
    fun deactivate() {
        wantedGainDb = null
        dumpedThisActivation = false
        restoreHdCodecPref()
        scope.launch {
            localEngine?.let { runCatching { it.release() } }
            localEngine = null
            localFailed = false // allow the in-app host to try again next time
            bound?.let { runCatching { it.clear() } }
            unbind()
            _state.update { it.copy(engine = "", effect = "", watchdog = false, effectApplied = null) }
        }
    }

    suspend fun apply(gainDb: Float) {
      applyMutex.withLock {
        wantedGainDb = gainDb

        // Host 1: our own process.
        if (!forceShizuku) {
            val existing = localEngine
            if (existing != null) {
                runCatching { existing.setGain(gainDb) }
                setLocalState(existing, gainDb)
                return@withLock
            }
            if (!localFailed) {
                try {
                    val e = PreampEngine.create()
                    e.setGain(gainDb)
                    localEngine = e
                    Telemetry.event("engine_created", mapOf("host" to "local", "engine" to e.describe))
                    setLocalState(e, gainDb)
                    return@withLock
                } catch (ex: Exception) {
                    localFailed = true
                    localError = ex.message ?: ex.javaClass.simpleName
                    Telemetry.event(
                        "engine_error",
                        mapOf("host" to "local", "error" to localError),
                    )
                }
            }
        }

        // Host 2: Shizuku UserService (shell uid).
        val svc = connect()
        if (svc == null) {
            _state.update { it.copy(engine = "", effectApplied = null) }
            return@withLock
        }
        runCatching { svc.setGain(gainDb) }
        val status = runCatching { svc.status() }.getOrDefault("")
        val applied = runCatching { svc.effectHealthy(gainDb) }.getOrNull()
        val shown = if (status.startsWith("error") && localError.isNotEmpty() && !forceShizuku) {
            "$status (in-app attach also failed: $localError)"
        } else {
            status
        }
        _state.update {
            it.copy(
                engine = if (status.startsWith("active")) "shizuku" else "",
                effect = shown,
                effectApplied = if (status.startsWith("active")) applied else null,
            )
        }
        val key = "${gainDb}|shizuku|$applied"
        if (key != lastApplyKey) {
            lastApplyKey = key
            Telemetry.event(
                "apply",
                mapOf(
                    "host" to "shizuku",
                    "gain_db" to gainDb,
                    "status" to status,
                    "applied" to applied,
                    "routes" to appContext?.let { AudioRoutes.snapshot(it) },
                ),
            )
        }
      }
      // Outside the mutex: armWatchdog/maybeDumpAf bind the UserService,
      // which can suspend for a long time on a bad bind — a hung bind inside
      // the lock froze every later apply ("Connecting…" forever).
      armWatchdog(gainDb)
      maybeDumpAf()
      checkHdBypass()
    }

    /** One AudioFlinger excerpt per activation (not per slider move): the
     *  connect-headphones-then-enable repro changes nothing afterwards, so
     *  this snapshot shows which output thread media plays on and whether
     *  our effect chain is attached to it. The UserService bind can lag
     *  (version bumps respawn the helper process) — wait for it, up to
     *  ~24s, instead of skipping the dump silently. */
    private fun maybeDumpAf() {
        if (dumpedThisActivation) return
        scope.launch {
            repeat(8) {
                if (bound != null) {
                    dumpedThisActivation = true
                    dumpAf("activate")
                    return@launch
                }
                delay(3000)
            }
            if (!dumpedThisActivation) {
                Telemetry.event(
                    "af_dump_unavailable",
                    mapOf("why" to "Shizuku UserService unbound for 24s after activation"),
                )
            }
        }
    }

    private fun setLocalState(engine: PreampEngine, gainDb: Float) {
        val applied = engine.applied(gainDb)
        _state.update { st ->
            st.copy(
                engine = "local/${engine.describe}",
                effect = "active $gainDb dB (${engine.describe}, in-app)",
                effectApplied = applied,
            )
        }
        val key = "${gainDb}|local/${engine.describe}|$applied"
        if (key != lastApplyKey) {
            lastApplyKey = key
            Telemetry.event(
                "apply",
                mapOf(
                    "host" to "local",
                    "gain_db" to gainDb,
                    "health" to engine.health(),
                    "routes" to appContext?.let { AudioRoutes.snapshot(it) },
                ),
            )
        }
    }

    // ---- Route-change healing -------------------------------------------------

    /**
     * Debounced re-arm: attach a fresh effect to the current active output
     * thread, then release the old one (see [PreampEngine.swapIn]).
     */
    private fun scheduleRearm(reason: String) {
        rearmJob?.cancel()
        rearmJob = scope.launch {
            delay(1500) // route churn settles (BT connects burst callbacks)
            rearm(reason)
        }
    }

    private suspend fun rearm(reason: String) {
        val gainDb = wantedGainDb ?: return
        val engine = localEngine
        if (engine != null) {
            try {
                localEngine = PreampEngine.swapIn(engine, gainDb)
                Telemetry.event(
                    "rearm",
                    mapOf(
                        "reason" to reason, "host" to "local",
                        "health" to localEngine?.health(),
                    ),
                )
                setLocalState(localEngine!!, gainDb)
            } catch (ex: Exception) {
                // Fresh attach failed — the old engine is still live; keep it.
                Telemetry.event(
                    "rearm_failed",
                    mapOf(
                        "reason" to reason, "host" to "local",
                        "error" to (ex.message ?: ex.javaClass.simpleName),
                        "health" to engine.health(),
                    ),
                )
            }
        }
        val svc = bound
        if (svc != null && engine == null) {
            val ok = runCatching { svc.rearm(gainDb); true }.getOrDefault(false)
            val status = runCatching { svc.status() }.getOrDefault("")
            Telemetry.event("rearm", mapOf("reason" to reason, "host" to "shizuku", "ok" to ok, "status" to status))
            _state.update {
                it.copy(
                    engine = if (status.startsWith("active")) "shizuku" else "",
                    effect = status,
                    effectApplied = if (status.startsWith("active")) runCatching { svc.effectHealthy(gainDb) }.getOrNull() else null,
                )
            }
        }
        dumpAf(reason)
        checkHdBypass()
    }

    /** Evidence for Bluetooth-only failures: which AudioFlinger threads are
     *  alive (deep buffer vs offload vs direct), their devices, and whether
     *  our effect chain is attached. Shell uid only — skipped when the
     *  UserService isn't bound. */
    private fun dumpAf(reason: String) {
        val svc = bound ?: return
        scope.launch {
            val excerpt = runCatching { svc.dumpAf() }.getOrDefault("")
            if (excerpt.isNotEmpty()) {
                Telemetry.event("af_dump", mapOf("reason" to reason, "excerpt" to excerpt.take(134000)))
            }
        }
    }

    private suspend fun onRouteChanged(
        added: List<Map<String, Any?>>,
        removed: List<Map<String, Any?>>,
    ) {
        val ctx = appContext
        val health = localEngine?.health()
        Telemetry.event(
            "route_change",
            mapOf(
                "added" to added,
                "removed" to removed,
                "health" to health,
                "routes" to (ctx?.let { AudioRoutes.snapshot(it) }),
            ),
        )
        if (wantedGainDb != null) scheduleRearm("route_change")
    }

    // ---- HD/LE codec bypass --------------------------------------------------

    /**
     * Hi-res Bluetooth (LDAC over LE audio, or any >48 kHz sink) streams
     * directly to the headphones and never passes the AudioFlinger output
     * mix — a session-0 effect can never apply there. Best effort: flip the
     * same per-device "HD Audio" codec preference the Settings UI uses
     * (shell uid via Shizuku), forcing the classic SBC mixer path, and
     * restore it when the preamp stops. If the lever doesn't take on this
     * ROM, the UI says so and telemetry carries the evidence for the next
     * step.
     */
    private var hdRestore: Pair<String, String>? = null // settings key -> old value

    private fun checkHdBypass() {
        val ctx = appContext ?: return
        val route = (AudioRoutes.snapshot(ctx)["media_route"] as? List<Map<String, Any?>>)
            ?.firstOrNull { (it["type"] as? String)?.startsWith("bt") == true }
        if (route == null || route["hd"] != true) {
            restoreHdCodecPref()
            if (_state.value.hdBypass != null || _state.value.hdDowngraded) {
                _state.update { it.copy(hdBypass = null, hdDowngraded = false) }
            }
            return
        }
        val name = (route["name"] as? String)?.removePrefix("LE_") ?: "Bluetooth"
        _state.update { it.copy(hdBypass = name) }
        if (hdRestore == null) scope.launch { downgradeHdCodecPref(route) }
    }

    private suspend fun downgradeHdCodecPref(route: Map<String, Any?>) {
        val svc = bound ?: return
        val mac = (route["address"] as? String).orEmpty()
        // AOSP per-device pref ("bluetooth_a2dp_optional_codecs_<MAC>") and
        // the legacy global key — the Settings "HD Audio" toggle backs
        // these. Values: -1 unknown / 0 disabled / 1 enabled.
        val keys = listOf(
            "bluetooth_a2dp_optional_codecs_$mac",
            "bluetooth_a2dp_optional_codecs_enabled",
        )
        val reads = keys.associate { k -> k to svc.runCmd("settings get global $k").trim() }
        Telemetry.event(
            "hd_bypass",
            mapOf(
                "route" to route,
                "reads" to reads,
                "codec" to svc.runCmd(
                    "dumpsys bluetooth_manager 2>/dev/null | " +
                        "grep -iE 'codec|ldac|le_audio|a2dp' | head -c 3000",
                ).take(3000),
                "bm_cmds" to svc.runCmd("cmd bluetooth_manager help 2>&1 | head -c 2000").take(2000),
            ),
        )
        val key = keys.firstOrNull { reads[it]?.toIntOrNull() == 1 } ?: return
        val old = reads[key] ?: return
        svc.runCmd("settings put global $key 0")
        hdRestore = key to old
        _state.update { it.copy(hdDowngraded = true) }
        Telemetry.event("hd_codec_downgraded", mapOf("key" to key, "old" to old))
    }

    private fun restoreHdCodecPref() {
        val (key, old) = hdRestore ?: return
        hdRestore = null
        val svc = bound
        scope.launch {
            if (svc != null) {
                svc.runCmd("settings put global $key $old")
                Telemetry.event("hd_codec_restored", mapOf("key" to key, "value" to old))
            }
        }
    }

    // ---- Shizuku binding -------------------------------------------------------

    private suspend fun armWatchdog(gainDb: Float) {
        if (bound == null && !(gainDb < 0 && permissionGranted())) {
            if (_state.value.watchdog) _state.update { it.copy(watchdog = false) }
            return
        }
        val svc = bound ?: connect() ?: run {
            _state.update { it.copy(watchdog = false) }
            return
        }
        val ok = runCatching { svc.watch(gainDb, heartbeat); true }.getOrDefault(false)
        _state.update { it.copy(watchdog = ok) }
    }

    /** Suspends until the UserService is bound; null if Shizuku is unusable
     *  or the bind doesn't complete within [connectTimeoutMs] (a hung
     *  bindUserService — e.g. the UserService version bump forcing a respawn
     *  that never finishes — must not wedge the controller forever). */
    private suspend fun connect(): IPreampService? {
        var timedOut = false
        val res = withTimeoutOrNull(connectTimeoutMs) {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { timedOut = true; failPending() }
                var resumed = false
                fun tryResume(v: IPreampService?) {
                    if (resumed) return
                    resumed = true
                    cont.resume(v)
                }
                synchronized(waiters) {
                    bound?.let {
                        tryResume(it)
                        return@suspendCancellableCoroutine
                    }
                    waiters += { tryResume(it) }
                    if (connecting) return@suspendCancellableCoroutine
                    connecting = true
                }
                val a = args
                if (a == null || !permissionGranted()) {
                    failPending()
                    return@suspendCancellableCoroutine
                }
                val c = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder) {
                        synchronized(waiters) {
                            connecting = false
                            bound = IPreampService.Stub.asInterface(service)
                        }
                        flush(bound)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        synchronized(waiters) {
                            bound = null
                            connecting = false
                        }
                        _state.update { it.copy(engine = "", effect = "", watchdog = false) }
                        flush(null)
                    }
                }
                conn = c
                val ok = runCatching { Shizuku.bindUserService(a, c) }.isSuccess
                if (!ok) failPending()
            }
        }
        if (timedOut) {
            Telemetry.event("shizuku_bind_timeout", mapOf("timeout_ms" to connectTimeoutMs))
        }
        return res
    }

    private fun failPending() {
        synchronized(waiters) { connecting = false }
        flush(null)
    }

    private fun flush(svc: IPreampService?) {
        val list = synchronized(waiters) {
            val l = waiters.toList()
            waiters.clear()
            l
        }
        list.forEach { it(svc) }
    }

    fun unbind() {
        val a = args ?: return
        val c = conn ?: return
        runCatching {
            Shizuku.unbindUserService(a, c, true)
        }
        conn = null
        synchronized(waiters) {
            bound = null
            connecting = false
        }
    }
}
