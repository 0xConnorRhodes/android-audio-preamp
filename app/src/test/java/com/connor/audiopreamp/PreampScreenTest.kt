package com.connor.audiopreamp

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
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

    private fun setContent(state: PreampController.State, enabled: Boolean, gainDb: Float, onReset: () -> Unit = {}) {
        rule.setContent {
            PreampScreen(
                state = state,
                enabled = enabled,
                gainDb = gainDb,
                onGainChange = {},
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
                shizukuRunning = true, permission = true, bound = true,
                effect = "active 3.5 dB",
            ),
            enabled = true,
            gainDb = 3.5f,
        )
        rule.onNodeWithText("Audio Preamp").assertIsDisplayed()
        rule.onNodeWithText("+3.5 dB").assertIsDisplayed()
        rule.onNodeWithText("active 3.5 dB").assertIsDisplayed()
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
    fun showsShizukuNotRunning() {
        setContent(
            state = PreampController.State(shizukuRunning = false),
            enabled = true,
            gainDb = 0f,
        )
        rule.onNodeWithText("Shizuku is not running — start Shizuku").assertIsDisplayed()
    }

    @Test
    fun surfacesEffectErrorsFromUserService() {
        setContent(
            state = PreampController.State(
                shizukuRunning = true, permission = true, bound = true,
                effect = "error: Cannot create effect",
            ),
            enabled = true,
            gainDb = 0f,
        )
        rule.onNodeWithText("error: Cannot create effect").assertIsDisplayed()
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
