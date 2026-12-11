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
    loggingEnabled: Boolean = false,
    onLoggingChange: (Boolean) -> Unit = {},
    onRequestPermission: () -> Unit,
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

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Logging", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Saves a log file on this device for debugging. " +
                            "Nothing is sent anywhere.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = loggingEnabled,
                    onCheckedChange = onLoggingChange,
                    modifier = Modifier.semantics { contentDescription = "logging toggle" },
                )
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
