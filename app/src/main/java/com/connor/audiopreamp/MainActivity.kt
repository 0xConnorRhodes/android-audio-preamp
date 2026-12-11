package com.connor.audiopreamp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.connor.audiopreamp.telemetry.Telemetry
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        lifecycleScope.launch { PreampController.refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PreampController.init(this)

        // System bar icons pair with the system theme backdrop: white icons
        // on the dark surface, dark icons on the light surface. The
        // SideEffect in setContent keeps this correct on a live theme flip.
        val dark = isDarkUiMode(resources.configuration.uiMode)
        val barStyle = if (dark) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)

        // e2e/debug entries: see maybeHandleIntent (force the Shizuku
        // fallback host; exercise the in-app pause path).
        maybeHandleIntent(intent)

        setContent {
            val darkTheme = isSystemInDarkTheme()
            SideEffect {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
            PreampTheme(darkTheme = darkTheme) {
                val controllerState by PreampController.state.collectAsState()
                val prefs = remember { PreampPrefs(this) }
                var enabled by remember { mutableStateOf(prefs.enabled) }
                var loggingEnabled by remember { mutableStateOf(prefs.loggingEnabled) }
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
                    loggingEnabled = loggingEnabled,
                    onLoggingChange = { want ->
                        loggingEnabled = want
                        prefs.loggingEnabled = want
                        Telemetry.setLoggingEnabled(want)
                    },
                    onReset = {
                        gainDb = 0f
                        pendingGain = 0f
                    },
                    onRequestPermission = {
                        runCatching { Shizuku.requestPermission(0) }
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
            TestTone.start()
        }
        if (intent?.getBooleanExtra("stop_test_tone", false) == true) {
            TestTone.stop()
        }
        // e2e: exercise the in-app pause path (whichever host can pause).
        if (intent?.getBooleanExtra("safety_test_pause", false) == true) {
            PreampController.pauseMediaNow(this, "test")
        }
        // e2e: die UNGRACEFULLY (SIGKILL self — no handlers, no onDestroy).
        if (intent?.getBooleanExtra("safety_test_kill", false) == true) {
            android.os.Process.killProcess(android.os.Process.myPid())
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
