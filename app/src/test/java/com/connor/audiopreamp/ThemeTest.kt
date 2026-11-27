package com.connor.audiopreamp

import android.content.res.Configuration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ThemeTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun isDarkUiModeReadsNightMask() {
        assertTrue(isDarkUiMode(Configuration.UI_MODE_NIGHT_YES))
        assertFalse(isDarkUiMode(Configuration.UI_MODE_NIGHT_NO))
        assertFalse(isDarkUiMode(Configuration.UI_MODE_NIGHT_UNDEFINED))
        // Other uiMode bits (type etc.) must not leak into the night check.
        assertTrue(isDarkUiMode(Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL))
    }

    @Test
    fun colorSchemesDifferBetweenDarkAndLight() {
        val dark = preampColorScheme(darkTheme = true)
        val light = preampColorScheme(darkTheme = false)
        assertNotEquals(light.background, dark.background)
        assertNotEquals(light.surface, dark.surface)
        assertNotEquals(light.onSurface, dark.onSurface)
        assertEquals(dark.background, preampColorScheme(darkTheme = true).background)
    }

    @Test
    fun screenRendersInDarkScheme() {
        rule.setContent {
            PreampTheme(darkTheme = true) {
                PreampScreen(
                    state = PreampController.State(),
                    enabled = false,
                    gainDb = 0f,
                    onGainChange = {},
                    onEnabledChange = {},
                    onReset = {},
                    onRequestPermission = {},
                )
            }
        }
        rule.onNodeWithText("Audio Preamp").assertIsDisplayed()
        rule.onNodeWithText("Off").assertIsDisplayed()
    }

    @Test
    fun screenRendersInLightScheme() {
        rule.setContent {
            PreampTheme(darkTheme = false) {
                PreampScreen(
                    state = PreampController.State(),
                    enabled = false,
                    gainDb = 0f,
                    onGainChange = {},
                    onEnabledChange = {},
                    onReset = {},
                    onRequestPermission = {},
                )
            }
        }
        rule.onNodeWithText("Audio Preamp").assertIsDisplayed()
    }
}
