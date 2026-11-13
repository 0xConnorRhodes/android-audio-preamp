package com.connor.audiopreamp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    /** Scratch catch-engine holder (see catch_session extra). */
    private var scratchCatchEngine: PreampEffect? = null

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        lifecycleScope.launch { PreampController.refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PreampController.init(this)

        // e2e/debug entries: see maybeHandleIntent (force the Shizuku
        // fallback host; exercise the in-app pause path).
        maybeHandleIntent(intent)

        setContent {
            MaterialTheme {
                val controllerState by PreampController.state.collectAsState()
                val prefs = remember { PreampPrefs(this) }
                var enabled by remember { mutableStateOf(prefs.enabled) }
                var gainDb by remember { mutableFloatStateOf(prefs.gainDb) }
                var pendingGain by remember { mutableStateOf<Float?>(null) }

                val notifPerm = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) {}

                // Keep the status card honest while the screen is open.
                LaunchedEffect(Unit) {
                    while (true) {
                        PreampController.refresh()
                        delay(1000)
                    }
                }

                // Live-apply slider drags, debounced.
                LaunchedEffect(pendingGain) {
                    pendingGain?.let { db ->
                        delay(120)
                        prefs.gainDb = db
                        if (enabled) {
                            PreampController.apply(db)
                            PreampForegroundService.updateNotification(this@MainActivity, db)
                        }
                        pendingGain = null
                    }
                }

                PreampScreen(
                    state = controllerState,
                    enabled = enabled,
                    gainDb = gainDb,
                    onGainChange = {
                        gainDb = PreampMath.clampDb(it)
                        pendingGain = gainDb
                    },
                    onEnabledChange = { want ->
                        enabled = want
                        prefs.enabled = want
                        if (want) {
                            if (Build.VERSION.SDK_INT >= 33 &&
                                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            PreampForegroundService.start(this@MainActivity)
                        } else {
                            PreampForegroundService.stop(this@MainActivity)
                        }
                    },
                    onReset = {
                        gainDb = 0f
                        pendingGain = 0f
                    },
                    onRequestPermission = {
                        runCatching { Shizuku.requestPermission(0) }
                    },
                    onOpenShizuku = {
                        runCatching {
                            startActivity(
                                packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api"),
                            )
                        }
                    },
                )
            }
        }
    }

    private fun maybeHandleIntent(intent: Intent?) {
        // e2e/debug entry: force the Shizuku fallback host even when the
        // in-app engine would attach (the FGS itself is not exported).
        if (intent?.getBooleanExtra(PreampForegroundService.EXTRA_FORCE_SHIZUKU, false) == true) {
            PreampForegroundService.start(this, forceShizuku = true)
        }
        if (intent?.getBooleanExtra("force_le", false) == true) {
            // E2E: exercise the LoudnessEnhancer fallback (emulator DP sw
            // impl ignores input gain — see PreampEngine.forceLoudnessEnhancer).
            PreampEngine.forceLoudnessEnhancer = true
        }
        // "n0.5" / "p6.0" — am start --es chokes on values with leading dashes.
        intent?.getStringExtra("self_tone_gain_db")?.let { v ->
            val f = runCatching {
                (if (v.startsWith("n")) "-" + v.substring(1) else v).toFloat()
            }
            TestTone.selfSessionGainDb = f.getOrNull()
        }
        if (intent?.getBooleanExtra("play_test_tone", false) == true) {
            // Playback shape extras (tone_usage/tone_content/tone_perf/tone_src)
            // let scenarios play a Google-reply-shaped track (or real TTS
            // speech) instead of the default media/music one.
            val usage = intent.getStringExtra("tone_usage")
            val content = intent.getStringExtra("tone_content")
            val perf = intent.getStringExtra("tone_perf")
            val src = intent.getStringExtra("tone_src")
            if (usage != null || content != null || perf != null || src != null) {
                TestTone.appContext = applicationContext
                TestTone.configure(usage, content, perf, src)
                TestTone.stop()
            }
            TestTone.start()
        }
        if (intent?.getBooleanExtra("stop_test_tone", false) == true) {
            TestTone.stop()
        }
        // e2e: exercise the in-app pause path (whichever host can pause).
        if (intent?.getBooleanExtra("safety_test_pause", false) == true) {
            PreampController.pauseMediaNow(this, "test")
        }
        // Scratch probe: per-session catcher on a foreign session id — via
        // the SHIPPING engine path (DynamicsProcessing), not the old
        // LoudnessEnhancer experiment, so e2e validates the real mechanism.
        intent?.getStringExtra("catch_session")?.toIntOrNull()?.let { sid ->
            intent?.getStringExtra("catch_gain_db")?.let { v ->
                val f = runCatching {
                    (if (v.startsWith("n")) "-" + v.substring(1) else v).toFloat()
                }
                scratchCatchEngine?.let { old -> runCatching { old.release() } }
                val e = PreampEngine.create(sid)
                e.setGain(f.getOrDefault(-6f))
                scratchCatchEngine = e
            }
        }
        // e2e: die UNGRACEFULLY (SIGKILL self — no handlers, no onDestroy).
        if (intent?.getBooleanExtra("safety_test_kill", false) == true) {
            android.os.Process.killProcess(android.os.Process.myPid())
        }
        // e2e/debug: force the session-catcher coverage decision.
        intent?.getStringExtra("catcher_coverage")?.let { v ->
            PreampController.catcherCoverageOverride = v.ifBlank { null }
            PreampController.sessionCatcherOverride = when (v) {
                "uncovered" -> true
                "covered" -> false
                else -> null
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        maybeHandleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        runCatching { Shizuku.addRequestPermissionResultListener(permListener) }
    }

    override fun onStop() {
        runCatching { Shizuku.removeRequestPermissionResultListener(permListener) }
        super.onStop()
    }
}
