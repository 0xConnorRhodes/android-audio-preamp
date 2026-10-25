package com.connor.audiopreamp

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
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
 */
object PreampController {

    data class State(
        val shizukuRunning: Boolean = false,
        val permission: Boolean = false,
        /** "" = no live engine; "local/DynamicsProcessing", "shizuku". */
        val engine: String = "",
        /** Last status line ("active 3.5 dB (…)" / "error: …"). */
        val effect: String = "",
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var args: Shizuku.UserServiceArgs? = null
    private var conn: ServiceConnection? = null

    @Volatile private var bound: IPreampService? = null
    @Volatile private var wantedGainMb: Int? = null
    @Volatile private var forceShizuku = false

    private var localEngine: PreampEngine? = null
    private var localFailed = false
    private var localError: String = ""

    private var connecting = false
    private val waiters = mutableListOf<(IPreampService?) -> Unit>()

    fun init(context: Context) {
        if (args == null) {
            args = Shizuku.UserServiceArgs(
                ComponentName(context, PreampUserService::class.java),
            )
                .processNameSuffix("preamp")
                .version(2)
        }
        Shizuku.addBinderReceivedListenerSticky { scope.launch { refresh() } }
        Shizuku.addBinderDeadListener {
            bound = null
            _state.update { it.copy(engine = "", effect = "") }
        }
    }

    private fun shizukuRunning(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun permissionGranted(): Boolean = shizukuRunning() && runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Re-check Shizuku availability; heal a lost engine if active. */
    suspend fun refresh() {
        val running = shizukuRunning()
        _state.update {
            it.copy(shizukuRunning = running, permission = running && permissionGranted())
        }
        val gain = wantedGainMb ?: return
        if (localEngine != null || bound != null) return
        apply(gain)
    }

    /** FGS started, or the user changed the gain while active. */
    fun activate(gainMb: Int, forceShizukuHost: Boolean = false) {
        wantedGainMb = gainMb
        forceShizuku = forceShizukuHost
        scope.launch {
            if (forceShizukuHost) {
                localEngine?.let { runCatching { it.release() } }
                localEngine = null
                localFailed = true // stay off the local path while forced
            }
            apply(gainMb)
        }
    }

    /** FGS stopped / user disabled: release the effect everywhere. */
    fun deactivate() {
        wantedGainMb = null
        scope.launch {
            localEngine?.let { runCatching { it.release() } }
            localEngine = null
            localFailed = false // allow the in-app host to try again next time
            bound?.let { runCatching { it.clear() } }
            unbind()
            _state.update { it.copy(engine = "", effect = "") }
        }
    }

    suspend fun apply(gainMb: Int) {
        wantedGainMb = gainMb
        val gainDb = gainMb / 10f

        // Host 1: our own process.
        if (!forceShizuku) {
            val existing = localEngine
            if (existing != null) {
                runCatching { existing.setGain(gainDb) }
                _state.update { st ->
                    st.copy(
                        engine = "local/${existing.describe}",
                        effect = "active $gainDb dB (${existing.describe}, in-app)",
                    )
                }
                return
            }
            if (!localFailed) {
                try {
                    val e = PreampEngine.create()
                    e.setGain(gainDb)
                    localEngine = e
                    _state.update { st ->
                        st.copy(
                            engine = "local/${e.describe}",
                            effect = "active $gainDb dB (${e.describe}, in-app)",
                        )
                    }
                    return
                } catch (ex: Exception) {
                    localFailed = true
                    localError = ex.message ?: ex.javaClass.simpleName
                }
            }
        }

        // Host 2: Shizuku UserService (shell uid).
        val svc = connect()
        if (svc == null) {
            _state.update { it.copy(engine = "") }
            return
        }
        runCatching { svc.setGain(gainMb) }
        val status = runCatching { svc.status() }.getOrDefault("")
        val shown = if (status.startsWith("error") && localError.isNotEmpty() && !forceShizuku) {
            "$status (in-app attach also failed: $localError)"
        } else {
            status
        }
        _state.update {
            it.copy(engine = if (status.startsWith("active")) "shizuku" else "", effect = shown)
        }
    }

    /** Suspends until the UserService is bound; null if Shizuku is unusable. */
    private suspend fun connect(): IPreampService? = suspendCancellableCoroutine { cont ->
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
                _state.update { it.copy(engine = "", effect = "") }
                flush(null)
            }
        }
        conn = c
        val ok = runCatching { Shizuku.bindUserService(a, c) }.isSuccess
        if (!ok) failPending()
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
