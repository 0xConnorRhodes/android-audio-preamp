package com.connor.audiopreamp

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PreampScreenTest {

    @get:Rule
    val rule = createComposeRule()

    private fun setContent(
        state: PreampController.State,
        enabled: Boolean,
        gainDb: Float,
        onReset: () -> Unit = {},
        onGainChange: (Float) -> Unit = {},
    ) {
        rule.setContent {
            PreampScreen(
                state = state,
                enabled = enabled,
                gainDb = gainDb,
                onGainChange = onGainChange,
                onEnabledChange = {},
                onReset = onReset,
                onRequestPermission = {},
            )
        }
    }

    @Test
    fun showsActiveStateAndGain() {
        setContent(
            state = PreampController.State(
                shizukuRunning = false, permission = false,
                engine = "local/DynamicsProcessing",
                effect = "active 3.5 dB (DynamicsProcessing, in-app)",
            ),
            enabled = true,
            gainDb = 3.5f,
        )
        rule.onNodeWithText("Audio Preamp").assertIsDisplayed()
        rule.onNodeWithText("+3.5 dB").assertIsDisplayed()
        rule.onNodeWithText("active 3.5 dB (DynamicsProcessing, in-app)").assertIsDisplayed()
    }

    @Test
    fun showsOffWhenDisabled() {
        setContent(
            state = PreampController.State(),
            enabled = false,
            gainDb = 0f,
        )
        rule.onNodeWithText("Off").assertIsDisplayed()
        rule.onNodeWithText("0.0 dB").assertIsDisplayed()
    }

    @Test
    fun showsShizukuMissingWhenNoEngine() {
        setContent(
            state = PreampController.State(shizukuRunning = false),
            enabled = true,
            gainDb = 0f,
        )
        rule.onNodeWithText("No engine in-app; Shizuku is not running").assertIsDisplayed()
    }

    @Test
    fun surfacesEffectErrorsFromUserService() {
        setContent(
            state = PreampController.State(
                shizukuRunning = true, permission = true,
                engine = "",
                effect = "error: Cannot initialize effect engine (uid 2000, Shizuku)",
            ),
            enabled = true,
            gainDb = 0f,
        )
        rule.onNodeWithText("error: Cannot initialize effect engine (uid 2000, Shizuku)")
            .assertIsDisplayed()
    }

    @Test
    fun minusPlusButtonsStepHalfDb() {
        var got = 0f
        setContent(PreampController.State(), enabled = false, gainDb = 0f, onGainChange = { got = it })
        rule.onNodeWithContentDescription("preamp minus").performClick()
        org.junit.Assert.assertEquals(-0.5f, got)
        rule.onNodeWithContentDescription("preamp plus").performClick()
        org.junit.Assert.assertEquals(0.5f, got)
    }

    @Test
    fun minusClampsAtRangeFloor() {
        var got = 0f
        setContent(PreampController.State(), enabled = false, gainDb = PreampMath.MIN_DB, onGainChange = { got = it })
        rule.onNodeWithContentDescription("preamp minus").performClick()
        org.junit.Assert.assertEquals(PreampMath.MIN_DB, got)
    }

    @Test
    fun showsWatchdogInStatusWhenArmed() {
        setContent(
            state = PreampController.State(
                shizukuRunning = false, permission = false,
                engine = "local/DynamicsProcessing",
                effect = "active -0.5 dB (DynamicsProcessing, in-app)",
                watchdog = true,
            ),
            enabled = true,
            gainDb = -0.5f,
        )
        rule.onNodeWithText("active -0.5 dB (DynamicsProcessing, in-app) · watchdog")
            .assertIsDisplayed()
    }

    @Test
    fun flagsWhenEffectAttachedButNotApplied() {
        // The XM3 bug class: engine attached and "active" in status, but the
        // framework reports it not enabled / no control / wrong gain — the
        // UI must say so instead of pretending everything is fine.
        setContent(
            state = PreampController.State(
                shizukuRunning = false, permission = false,
                engine = "local/DynamicsProcessing",
                effect = "active -6.0 dB (DynamicsProcessing, in-app)",
                effectApplied = false,
            ),
            enabled = true,
            gainDb = -6f,
        )
        rule.onNodeWithText(
            "active -6.0 dB (DynamicsProcessing, in-app) · NOT APPLIED — reconnect headphones or tap the slider",
        ).assertIsDisplayed()
    }

    @Test
    fun flagsHdAudioBypass() {
        setContent(
            state = PreampController.State(
                shizukuRunning = false, permission = false,
                engine = "local/DynamicsProcessing",
                effect = "active -19.5 dB (DynamicsProcessing, in-app)",
                hdBypass = "WH-1000XM3",
            ),
            enabled = true,
            gainDb = -19.5f,
        )
        rule.onNodeWithText(
            "active -19.5 dB (DynamicsProcessing, in-app) · HD audio on WH-1000XM3 bypasses the preamp — turn HD off for it",
        ).assertIsDisplayed()
    }

    @Test
    fun showsVoicePathWhenDirectPlaybackIsOff() {
        setContent(
            state = PreampController.State(
                shizukuRunning = true, permission = true,
                engine = "local/DynamicsProcessing",
                effect = "active -22.0 dB (DynamicsProcessing, in-app)",
                catcher = "on:0",
                voicePath = "forced",
            ),
            enabled = true,
            gainDb = -22f,
        )
        rule.onNodeWithText("Voice replies: direct playback off while preamp is on")
            .assertIsDisplayed()
        rule.onNodeWithContentDescription("preamp voice path").assertIsDisplayed()
    }

    @Test
    fun showsVoicePathWhenThePhoneBlocksTheSwitch() {
        setContent(
            state = PreampController.State(
                shizukuRunning = true, permission = true,
                engine = "local/DynamicsProcessing",
                effect = "active -22.0 dB (DynamicsProcessing, in-app)",
                catcher = "on:0",
                voicePath = "denied",
            ),
            enabled = true,
            gainDb = -22f,
        )
        rule.onNodeWithText(
            "Voice replies stay on a direct path — couldn't turn it off (still loud)",
        ).assertIsDisplayed()
    }

    @Test
    fun resetInvokesCallback() {
        var resets = 0
        setContent(
            state = PreampController.State(),
            enabled = false,
            gainDb = 12f,
            onReset = { resets++ },
        )
        rule.onNodeWithText("Reset to 0 dB").performClick()
        assertEquals(1, resets)
    }
}
