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
 * App-side glue to the Shizuku UserService ([PreampUserService]) that owns
 * the global LoudnessEnhancer. Pattern follows meeting_recorder's
 * ShizukuShell: one persistent ServiceConnection per bind cycle, waiter
 * list for concurrent connect() calls.
 *
 * Lifecycle: the FGS calls [activate]/[deactivate]; [refresh] (wired to
 * Shizuku binder received/dead listeners) re-checks availability and
 * re-applies the wanted gain after Shizuku restarts.
 */
object PreampController {

    data class State(
        val shizukuRunning: Boolean = false,
        val permission: Boolean = false,
        val bound: Boolean = false,
        /** Last status line from the user service ("active 3.5 dB" / "error: …"). */
        val effect: String = "",
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var args: Shizuku.UserServiceArgs? = null
    private var conn: ServiceConnection? = null

    @Volatile private var bound: IPreampService? = null

    /** Gain (mB) the user currently wants; null = inactive. */
    @Volatile private var wantedGainMb: Int? = null

    private var connecting = false
    private val waiters = mutableListOf<(IPreampService?) -> Unit>()

    fun init(context: Context) {
        if (args == null) {
            args = Shizuku.UserServiceArgs(
                ComponentName(context, PreampUserService::class.java),
            )
                .processNameSuffix("preamp")
                .version(1)
        }
        // Sticky: fires immediately if the binder is already alive, so a
        // running preamp heals itself after Shizuku restarts.
        Shizuku.addBinderReceivedListenerSticky { scope.launch { refresh() } }
        Shizuku.addBinderDeadListener {
            bound = null
            _state.update { it.copy(bound = false, effect = "") }
        }
    }

    private fun shizukuRunning(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun permissionGranted(): Boolean = shizukuRunning() && runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Re-check Shizuku availability; re-apply the wanted gain if active. */
    suspend fun refresh() {
        val running = shizukuRunning()
        _state.update {
            it.copy(shizukuRunning = running, permission = running && permissionGranted())
        }
        val gain = wantedGainMb
        if (gain != null && bound == null && permissionGranted()) apply(gain)
    }

    /** FGS started, or the user changed the gain while active. */
    fun activate(gainMb: Int) {
        wantedGainMb = gainMb
        scope.launch { apply(gainMb) }
    }

    /** FGS stopped / user disabled: release the effect and unbind. */
    fun deactivate() {
        wantedGainMb = null
        scope.launch {
            bound?.let { runCatching { it.clear() } }
            unbind()
        }
    }

    suspend fun apply(gainMb: Int) {
        wantedGainMb = gainMb
        val svc = connect()
        if (svc == null) {
            _state.update { it.copy(bound = false) }
            return
        }
        runCatching { svc.setGain(gainMb) }
        val status = runCatching { svc.status() }.getOrDefault("")
        _state.update { it.copy(bound = true, effect = status) }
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
                // User service process died; the next apply() rebinds.
                synchronized(waiters) {
                    bound = null
                    connecting = false
                }
                _state.update { it.copy(bound = false, effect = "") }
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
