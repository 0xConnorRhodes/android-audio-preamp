package com.connor.audiopreamp

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.connor.audiopreamp.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.asCoroutineDispatcher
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
 *
 * Concurrency contract (the BT-switch silence bug): ALL local-host engine
 * create/swap/release goes through [LocalHost]'s internal mutex, and the
 * route-change re-arm is debounced by [DebouncedTask] whose schedule step is
 * atomic. Apply/rearm/deactivate used to race; two concurrent swaps both
 * started from the same old engine and one fresh engine leaked while still
 * attached at -22 dB — media passed two effects in series (-44 dB) and went
 * silent while health readback looked perfect.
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
        /** Voice-catcher liveness: "off" / "unbound" (Shizuku down),
         *  "pending_probe", "on:N", "dump_empty", "parse_failed". */
        val catcher: String = "off",
        /** AAudio mmap policy while the preamp is on: "" unknown,
         *  "forced" (direct playback off, readback confirmed),
         *  "denied" (setprop did not stick — replies stay loud). */
        val voicePath: String = "",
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

    private var connecting = false
    private val waiters = mutableListOf<(IPreampService?) -> Unit>()

    /** A hung Shizuku bind must never wedge the controller. */
    private val connectTimeoutMs = 8_000L

    /** In-app engine slot: serializes apply/swapIn/reset/disable. */
    private val localHost = LocalHost { PreampEngine.create() }

    /** Per-session catcher for playback the session-0 engine misses (the
     *  Google-reply class: media speech on output threads without the
     *  session-0 chain). Inactive while Shizuku is down — the coverage
     *  decision needs dumpsys (shell uid); without evidence we keep
     *  yesterday's behavior instead of risking doubled attenuation. */
    private val catcherExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "preamp-catcher")
        }
    private val catcherScope = CoroutineScope(
        SupervisorJob() + catcherExecutor.asCoroutineDispatcher(),
    )
    private val sessionCatcher = PreampSessionCatcher(
        catcherScope,
        engineFactory = { session -> PreampEngine.create(session) },
        probe = {
            val svc = bound ?: return@PreampSessionCatcher null
            val dump = runCatching { svc.dumpAf() }.getOrNull().orEmpty()
            if (dump.isEmpty()) {
                catcherProbeFailed("dump_empty")
                return@PreampSessionCatcher null
            }
            svcBuild = Regex("# preamp-svc (\\S+)").find(dump)?.groupValues?.get(1) ?: ""
            val stale = svcBuild != BuildConfig.SOURCE_HASH
            if (stale && probeFailReport.maySend(System.currentTimeMillis())) {
                Telemetry.event(
                    "catcher_probe_failed",
                    mapOf(
                        "reason" to "svc_stale",
                        "svc_build" to svcBuild,
                        "app_build" to BuildConfig.SOURCE_HASH,
                    ),
                )
            }
            val coverage = AudioFlingerCoverage.parse(dump)
            val players = AudioFlingerCoverage.PlayerEvents.parsePlayers(dump)
            val usages = AudioFlingerCoverage.PlayerEvents.parse(dump)
            if (coverage == null) {
                catcherProbeFailed("parse_failed")
                return@PreampSessionCatcher null
            }
            catcherProbeHealth = "ok"
            pushCatcherState()
            PreampSessionCatcher.ProbeData(
                coverage = coverage,
                usages = usages,
                unparsedTrackRows = coverage.unparsedTrackRows,
                svcStale = svcBuild != BuildConfig.SOURCE_HASH,
                players = players,
                packages = refreshPackages(svc),
            )
        },
        report = { type, payload -> Telemetry.event(type, payload) },
    )
    private val playbackCallback = CatcherPlaybackCallback { sessionCatcher.poke() }

    /** Why the catcher's last sweep had no probe data: "unbound" (Shizuku
     *  service down), "dump_empty", "parse_failed" — or "ok". The reason
     *  string is what activate/rearm telemetry and the UI show, so a v19
     *  style silent no-op (catcher never ran; nobody knew) can't repeat. */
    @Volatile private var catcherProbeHealth: String? = null
    @Volatile private var catcherProbeHealthAt: Long = 0L

    /** Build identity reported by the running Shizuku service (first line
     *  of every dumpAf dump). "" = pre-stamp service (v21 or older).
     *  != BuildConfig.SOURCE_HASH => the shell process is an older APK's
     *  code and its dump pipeline is not the one this app shipped. */
    @Volatile private var svcBuild: String = ""

    /** uid → package, refreshed at most every 10 minutes. */
    private var packageByUid: Map<Int, String> = emptyMap()
    private var packagesAt: Long = 0L

    private val voiceLock = Mutex()
    /** Bumped on every activate so a late deactivate cannot restore the
     *  policy out from under a newer one. */
    private var activation: Int = 0
    /** Activation id whose setprop already completed. */
    private var voiceAppliedFor: Int = -1

    private suspend fun refreshPackages(svc: IPreampService): Map<Int, String> {
        val now = System.currentTimeMillis()
        if (packageByUid.isNotEmpty() && now - packagesAt < 10 * 60_000L) return packageByUid
        val text = runCatching { svc.runCmd("pm list packages -U") }.getOrNull().orEmpty()
        val parsed = AudioFlingerCoverage.PackageUids.parse(text)
        if (parsed.isNotEmpty()) {
            packageByUid = parsed
            packagesAt = now
        }
        return packageByUid
    }

    private fun catcherProbeFailed(reason: String) {
        catcherProbeHealth = reason
        catcherProbeHealthAt = System.currentTimeMillis()
        pushCatcherState()
        // Rate-limited evidence: the v19 phone test produced ZERO catcher
        // events because the probe silently returned null (Shizuku down).
        if (probeFailReport.maySend(System.currentTimeMillis())) {
            Telemetry.event(
                "catcher_probe_failed",
                mapOf(
                    "reason" to reason,
                    "preamp_active" to (wantedGainDb != null),
                ),
            )
        }
    }

    /** min-interval gate for catcher_probe_failed. */
    private val probeFailReport = RateLimitedReport(30_000L)

    /** Plain wall-clock min-interval gate; thread-safe enough for two
     *  racy calls to both pass — this only bounds telemetry spam. */
    private class RateLimitedReport(private val minMs: Long) {
        private var last = 0L
        @Synchronized fun maySend(now: Long): Boolean {
            if (now - last < minMs) return false
            last = now
            return true
        }
    }

    /** Catcher liveness for telemetry + UI, computed from state we hold. */
    private fun catcherSummary(): String = when {
        wantedGainDb == null -> "off"
        bound == null -> catcherProbeHealth?.takeIf { it != "ok" } ?: "unbound"
        catcherProbeHealth == null -> "pending_probe"
        catcherProbeHealth == "ok" ->
            if (svcBuild != BuildConfig.SOURCE_HASH) {
                "stale_service"
            } else {
                "on:${sessionCatcher.sessionCount}"
            }
        else -> catcherProbeHealth ?: "unknown"
    }

    private fun pushCatcherState() {
        _state.update { it.copy(catcher = catcherSummary()) }
    }

    /** Route churn produces bursts of device callbacks; re-arm once, 1.5 s
     *  after the burst settles. Scheduling is atomic — two callbacks racing
     *  must not produce two rearms (see [DebouncedTask]). */
    private val rearmScheduler = DebouncedTask(scope, 1500) { reason -> rearm(reason) }

    private var lastApplyKey: String? = null
    private var dumpedThisActivation = false

    /** e2e/debug lever: force the session-catcher coverage decision
     *  ("uncovered" / "covered" / null = probe normally). */
    @Volatile var catcherCoverageOverride: String? = null

    /** Backing for the catcher's override flag; null = probe normally. */
    var sessionCatcherOverride: Boolean?
        get() = sessionCatcher.override
        set(value) { sessionCatcher.override = value }

    private fun registerPlaybackCallback(context: Context) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        am.registerAudioPlaybackCallback(playbackCallback, Handler(Looper.getMainLooper()))
    }

    /** Playback already live when the preamp activates (a reply that began
     *  mid-preamp) must be judged without waiting for the next change. */
    private fun nudgeCatcher() {
        sessionCatcher.poke()
    }

    fun init(context: Context) {
        if (args != null) return // re-registering would duplicate callbacks
        appContext = context.applicationContext
        args = Shizuku.UserServiceArgs(
            ComponentName(context, PreampUserService::class.java),
        )
            .processNameSuffix("preamp")
            // Shizuku reuses a RUNNING service when the version constant is
            // unchanged — even if the APK's service code changed. v21
            // changed dumpAf() but kept version 12, so the Pixel kept
            // running the old pipeline and the players-table fix never
            // executed on the phone (the 13:48Z test: 125/125
            // no_usage_evidence). Version by app versionCode so every
            // release respawns the service — this class of staleness
            // cannot recur.
            .version(BuildConfig.VERSION_CODE)
        // Route changes (BT/wired/USB connect) both report routing evidence
        // and (debounced) re-arm the effect on the now-active output thread.
        AudioRoutes.register(context) { added, removed ->
            scope.launch { onRouteChanged(added, removed) }
        }
        // Watch playback for the session-catcher (uncovered-thread speech).
        registerPlaybackCallback(context)
        Shizuku.addBinderReceivedListenerSticky {
            scope.launch {
                refresh()
                // Shizuku may have come up while the preamp was already
                // active — sweep as soon as the service binds so a caught
                // session doesn't wait for the next playback change.
                sessionCatcher.poke()
            }
        }
        Shizuku.addBinderDeadListener {
            bound = null
            _state.update { it.copy(engine = "", effect = "", watchdog = false) }
            pushCatcherState()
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
        val gain = wantedGainDb
        if (gain == null) {
            val owed = appContext?.let { PreampPrefs(it).aaudioForced } == true
            if (owed && permissionGranted()) {
                val svc = connect()
                val generation = activation
                voiceLock.withLock { restoreVoiceRouteLocked(svc, generation) }
            }
            return
        }
        if (localHost.peek() != null || bound != null) {
            // Engine alive — but the death watchdog may still be unarmed
            // (e.g. permission just granted, Shizuku just came up).
            if (gain < 0 && bound == null && permissionGranted()) armWatchdog(gain)
            // activate()'s voice-route retries can expire before Shizuku is
            // granted. The binder-received refresh is the second chance.
            if (voiceAppliedFor != activation && permissionGranted()) {
                ensureVoiceRoute(activation)
            }
            return
        }
        apply(gain)
        if (voiceAppliedFor != activation && permissionGranted()) {
            ensureVoiceRoute(activation)
        }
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
        val generation = ++activation
        Telemetry.event(
            "activate",
            mapOf(
                "gain_db" to gainDb,
                "force_shizuku" to forceShizukuHost,
                "catcher" to catcherSummary(),
            ),
        )
        sessionCatcher.currentGain = gainDb
        sessionCatcher.start()
        nudgeCatcher()
        scope.launch {
            if (forceShizukuHost) localHost.disableForShizuku()
            apply(gainDb)
            // Probe AFTER the service bind has had its chance — a poke
            // before apply reports "unbound" even when Shizuku is healthy.
            nudgeCatcher()
            // The Google reply is AAudio mmap and never reaches the mixer.
            // Force the legacy path before the next utterance, not after
            // we notice one (that one is already on the direct thread).
            ensureVoiceRoute(generation)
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
        val generation = activation
        wantedGainDb = null
        dumpedThisActivation = false
        restoreHdCodecPref()
        val svc = bound
        scope.launch {
            // Restore AAudio before unbind: the shell process is what runs
            // setprop, and unbind tears it down. A newer activate() bumps
            // [activation] and this restore becomes a no-op.
            voiceLock.withLock { restoreVoiceRouteLocked(svc, generation) }
            sessionCatcher.currentGain = null
            sessionCatcher.releaseAll()
            sessionCatcher.stop()
            localHost.reset()
            bound?.let { runCatching { it.clear() } }
            unbind()
            catcherProbeHealth = null
            pushCatcherState()
            if (activation == generation) {
                _state.update {
                    it.copy(
                        engine = "", effect = "", watchdog = false, effectApplied = null,
                        voicePath = "",
                    )
                }
            } else {
                _state.update {
                    it.copy(engine = "", effect = "", watchdog = false, effectApplied = null)
                }
            }
        }
    }

    suspend fun apply(gainDb: Float) {
        wantedGainDb = gainDb
        sessionCatcher.currentGain = gainDb
        pushCatcherState()

        // Host 1: our own process. LocalHost serializes engine create/swap
        // against rearm() and deactivate() — without that, concurrent swaps
        // orphan engines on session 0 (the BT-switch silence bug).
        when (val r = localHost.apply(gainDb, forceShizuku)) {
            is LocalHost.Outcome.Ok -> {
                if (r.created) {
                    Telemetry.event(
                        "engine_created",
                        mapOf(
                            "host" to "local",
                            "engine" to r.engine.describe,
                            "engines_live" to PreampEngine.liveCount,
                        ),
                    )
                }
                setLocalState(r.engine, gainDb)
                return
            }
            is LocalHost.Outcome.Error -> {
                Telemetry.event("engine_error", mapOf("host" to "local", "error" to r.error))
            }
            LocalHost.Outcome.Skipped -> {}
        }

        // Host 2: Shizuku UserService (shell uid).
        val svc = connect()
        if (svc == null) {
            _state.update { it.copy(engine = "", effectApplied = null) }
            return
        }
        runCatching { svc.setGain(gainDb) }
        val status = runCatching { svc.status() }.getOrDefault("")
        val applied = runCatching { svc.effectHealthy(gainDb) }.getOrNull()
        val localError = localHost.lastError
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
                    "engines_live" to PreampEngine.liveCount,
                    "routes" to appContext?.let { AudioRoutes.snapshot(it) },
                ),
            )
        }
        // Outside any lock: armWatchdog/maybeDumpAf bind the UserService,
        // which can suspend for a long time on a bad bind — a hung bind while
        // holding the engine mutex froze every later apply
        // ("Connecting…" forever).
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

    private fun setLocalState(engine: PreampEffect, gainDb: Float) {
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
                    "engines_live" to PreampEngine.liveCount,
                    "health" to engine.health(),
                    "routes" to appContext?.let { AudioRoutes.snapshot(it) },
                ),
            )
        }
    }

    // ---- Route-change healing -------------------------------------------------

    /**
     * Debounced re-arm: attach a fresh effect to the current active output
     * thread, then release the old one (see [LocalHost.swapIn]). Scheduling
     * is atomic ([DebouncedTask]) — the phone fires device callbacks in
     * pairs µs apart and the old cancel+launch race produced two concurrent
     * rearms, which is how an engine leaked onto session 0 unnoticed.
     */
    private fun scheduleRearm(reason: String) {
        rearmScheduler.schedule(reason)
    }

    private suspend fun rearm(reason: String) {
        val gainDb = wantedGainDb ?: return
        val hadLocal = localHost.peek() != null
        try {
            val fresh = localHost.swapIn(gainDb)
            if (fresh != null) {
                val live = PreampEngine.liveCount
                // allowed = the slot's own engine + one per caught session
                Telemetry.event(
                    "rearm",
                    mapOf(
                        "reason" to reason, "host" to "local",
                        "engines_live" to live,
                        "sessions_caught" to sessionCatcher.sessionCount,
                        "catcher" to catcherSummary(),
                        "health" to fresh.health(),
                    ),
                )
                if (live > 1 + sessionCatcher.sessionCount) {
                    // An engine beyond the slot's own + catchers is attached
                    // somewhere and we lost the reference — double
                    // attenuation, the silence bug. Scream.
                    Telemetry.event("engine_leak", mapOf("live" to live, "reason" to reason))
                }
                setLocalState(fresh, gainDb)
            }
        } catch (ex: Exception) {
            // Fresh attach failed — the old engine is still live; keep it.
            Telemetry.event(
                "rearm_failed",
                mapOf(
                    "reason" to reason, "host" to "local",
                    "error" to (ex.message ?: ex.javaClass.simpleName),
                    "health" to localHost.peek()?.health(),
                ),
            )
        }
        if (!hadLocal) {
            val svc = bound
            if (svc != null) {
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
        val health = localHost.peek()?.health()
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

    // ---- AAudio mmap (voice replies that skip the mixer) ----------------------

    /**
     * While the preamp is on, try the AOSP mmap switch. Shell cannot set
     * `aaudio_config_prop`; the readback (not the command) is what
     * [State.voicePath] and the `aaudio_policy` event record. One attempt
     * per activation; retries only until Shizuku is up.
     */
    private suspend fun ensureVoiceRoute(generation: Int) {
        repeat(8) {
            if (activation != generation || wantedGainDb == null) return
            if (!permissionGranted()) {
                delay(3000)
                return@repeat
            }
            val svc = connect() ?: run {
                delay(3000)
                return@repeat
            }
            val done = voiceLock.withLock { applyVoiceRouteLocked(svc, generation) }
            if (done) return
            delay(3000)
        }
    }

    /** @return true when this activation is settled (applied, denied, or superseded). */
    private fun applyVoiceRouteLocked(svc: IPreampService, generation: Int): Boolean {
        if (activation != generation || wantedGainDb == null) return true
        if (voiceAppliedFor == generation) return true
        val before = AaudioPolicy.Reading(
            svc.runCmd("getprop ${AaudioPolicy.PROP_MMAP}").trim(),
            svc.runCmd("getprop ${AaudioPolicy.PROP_EXCLUSIVE}").trim(),
        )
        val ctx = appContext
        if (ctx != null && !PreampPrefs(ctx).aaudioForced) {
            PreampPrefs(ctx).saveAaudioPrev(before.mmap, before.exclusive)
        }
        // stderr is the denial ("Failed to set property … permission").
        // Stdout of getprop is the proof, and it stays empty for shell.
        val setprop = svc.runCmd(AaudioPolicy.forceCommand()).trim().take(500)
        if (activation != generation || wantedGainDb == null) {
            restoreVoiceRouteLocked(svc, generation)
            return true
        }
        val after = AaudioPolicy.Reading(
            svc.runCmd("getprop ${AaudioPolicy.PROP_MMAP}").trim(),
            svc.runCmd("getprop ${AaudioPolicy.PROP_EXCLUSIVE}").trim(),
        )
        val ok = AaudioPolicy.applied(after)
        voiceAppliedFor = generation
        Telemetry.event(
            "aaudio_policy",
            mapOf(
                "before_mmap" to before.mmap,
                "before_exclusive" to before.exclusive,
                "after_mmap" to after.mmap,
                "after_exclusive" to after.exclusive,
                "applied" to ok,
                "setprop" to setprop,
            ),
        )
        _state.update { it.copy(voicePath = if (ok) "forced" else "denied") }
        return true
    }

    private fun restoreVoiceRouteLocked(svc: IPreampService?, generation: Int) {
        // A newer activate() owns the policy now.
        if (activation != generation) return
        val ctx = appContext ?: return
        val prefs = PreampPrefs(ctx)
        if (!prefs.aaudioForced) {
            _state.update { it.copy(voicePath = "") }
            return
        }
        val s = svc ?: bound
        if (s == null) return // leave the flag set; refresh() retries
        s.runCmd(AaudioPolicy.restoreCommand(prefs.aaudioMmapPrev, prefs.aaudioExclPrev))
        val mmap = s.runCmd("getprop ${AaudioPolicy.PROP_MMAP}").trim()
        val exclusive = s.runCmd("getprop ${AaudioPolicy.PROP_EXCLUSIVE}").trim()
        prefs.clearAaudio()
        if (voiceAppliedFor == generation) voiceAppliedFor = -1
        Telemetry.event(
            "aaudio_policy_restore",
            mapOf("mmap" to mmap, "exclusive" to exclusive),
        )
        _state.update { it.copy(voicePath = "") }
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
                        // Service just became available — sweep immediately
                        // instead of waiting for the next poll/nudge.
                        sessionCatcher.poke()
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
