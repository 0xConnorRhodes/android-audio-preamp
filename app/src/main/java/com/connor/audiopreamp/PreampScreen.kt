package com.connor.audiopreamp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Pure UI: state in, callbacks out, so it renders under Robolectric.
 * Stable content descriptions ("preamp toggle", "preamp gain") drive the
 * e2e scenario taps.
 */
@Composable
fun PreampScreen(
    state: PreampController.State,
    enabled: Boolean,
    gainDb: Float,
    onGainChange: (Float) -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onReset: () -> Unit,
    onRequestPermission: () -> Unit,
    onOpenShizuku: () -> Unit = {},
) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                // targetSdk 35 enforces edge-to-edge: without inset padding the
                // top of this column (the enable switch) hides under the status
                // bar / camera cutout.
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Audio Preamp", style = MaterialTheme.typography.headlineMedium)
                Switch(
                    checked = enabled,
                    onCheckedChange = onEnabledChange,
                    modifier = Modifier.semantics { contentDescription = "preamp toggle" },
                )
            }

            Text(
                statusLine(state, enabled, gainDb),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Voice-catcher liveness — v19 shipped this state invisible: the
            // catcher silently no-ops without Shizuku, and the one platform
            // that needs it (the Pixel) had Shizuku down at test time.
            if (enabled) {
                val catcher = catcherLine(state)
                Text(
                    catcher.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (catcher.needsAttention) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.semantics { contentDescription = "preamp catcher status" },
                )
                if (catcher.needsAttention && state.shizukuRunning.not()) {
                    OutlinedButton(onClick = onOpenShizuku) {
                        Text("Open Shizuku")
                    }
                }
                val voice = voicePathLine(state.voicePath)
                if (voice != null) {
                    Text(
                        voice.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (voice.needsAttention) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.semantics {
                            contentDescription = "preamp voice path"
                        },
                    )
                }
            }

            // Grant button when Shizuku is needed: no engine yet (fallback
            // host required) OR attenuating (death watchdog required).
            if (state.shizukuRunning && !state.permission &&
                (state.engine.isEmpty() || gainDb < 0f)
            ) {
                OutlinedButton(onClick = onRequestPermission) {
                    Text("Grant Shizuku access")
                }
            }

            Text(
                PreampMath.formatDb(gainDb),
                style = MaterialTheme.typography.displayLarge,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalIconButton(
                    onClick = { onGainChange(PreampMath.clampDb(gainDb - PreampMath.STEP_DB)) },
                    modifier = Modifier.semantics { contentDescription = "preamp minus" },
                ) {
                    Icon(Icons.Default.Remove, contentDescription = null)
                }
                Slider(
                    value = gainDb,
                    onValueChange = onGainChange,
                    valueRange = PreampMath.MIN_DB..PreampMath.MAX_DB,
                    steps = PreampMath.steps(),
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "preamp gain" },
                )
                FilledTonalIconButton(
                    onClick = { onGainChange(PreampMath.clampDb(gainDb + PreampMath.STEP_DB)) },
                    modifier = Modifier.semantics { contentDescription = "preamp plus" },
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("-50 dB")
                Text("+15 dB")
            }

            OutlinedButton(onClick = onReset, modifier = Modifier.fillMaxWidth()) {
                Text("Reset to 0 dB")
            }

            Text(
                "Boosts or cuts all media audio system-wide — like the volume " +
                    "slider in the audiobook player, but for every app. " +
                    "Needs Shizuku running.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

internal fun statusLine(state: PreampController.State, enabled: Boolean, gainDb: Float): String = when {
    !enabled -> "Off"
    state.engine.isNotEmpty() -> state.effect.ifEmpty { "Active" } + when {
        state.hdDowngraded -> " · HD audio off for ${state.hdBypass} while preamp is on"
        state.hdBypass != null -> " · HD audio on ${state.hdBypass} bypasses the preamp — turn HD off for it"
        state.effectApplied == false -> " · NOT APPLIED — reconnect headphones or tap the slider"
        state.watchdog -> " · watchdog"
        gainDb < 0f && state.shizukuRunning && !state.permission -> " · watchdog needs permission"
        else -> ""
    }
    state.effect.startsWith("error") -> state.effect
    !state.shizukuRunning -> "No engine in-app; Shizuku is not running"
    !state.permission -> "No engine in-app; waiting for Shizuku permission…"
    else -> "Connecting…"
}

internal data class CatcherLine(val text: String, val needsAttention: Boolean)

/** Null when we have not tried the AAudio switch yet. */
internal fun voicePathLine(voicePath: String): CatcherLine? = when (voicePath) {
    "forced" -> CatcherLine(
        "Voice replies: direct playback off while preamp is on",
        false,
    )
    "denied" -> CatcherLine(
        "Voice replies stay on a direct path — couldn't turn it off (still loud)",
        true,
    )
    else -> null
}

internal fun catcherLine(state: PreampController.State): CatcherLine = when (state.catcher) {
    "off", "" -> CatcherLine("Voice catcher off", false)
    "unbound" -> CatcherLine(
        "Voice catcher idle — needs Shizuku (voice replies will be loud)",
        true,
    )
    "dump_empty" -> CatcherLine("Voice catcher: audio service dump empty", true)
    "parse_failed" -> CatcherLine("Voice catcher: audio service dump unreadable", true)
    "pending_probe" -> CatcherLine("Voice catcher: waiting for first probe…", false)
    else ->
        if (state.catcher.startsWith("stale_service")) {
            CatcherLine(
                "Voice catcher: stale service build — force-stop Audio Preamp, reopen, retry",
                true,
            )
        } else if (state.catcher.startsWith("on:")) {
            val n = state.catcher.removePrefix("on:")
            CatcherLine(
                if (n == "0") "Voice catcher: on, watching playback" else "Voice catcher: on, $n caught",
                false,
            )
        } else {
            CatcherLine("Voice catcher: ${state.catcher}", false)
        }
}
