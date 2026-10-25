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

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        lifecycleScope.launch { PreampController.refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PreampController.init(this)

        // e2e/debug entry: force the Shizuku fallback host even when the
        // in-app engine would attach (the FGS itself is not exported).
        if (intent?.getBooleanExtra(PreampForegroundService.EXTRA_FORCE_SHIZUKU, false) == true) {
            PreampForegroundService.start(this, forceShizuku = true)
        }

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
                            PreampController.apply(PreampMath.toMillibels(db))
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
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(PreampForegroundService.EXTRA_FORCE_SHIZUKU, false) == true) {
            PreampForegroundService.start(this, forceShizuku = true)
        }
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
