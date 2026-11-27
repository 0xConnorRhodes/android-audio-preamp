package com.connor.audiopreamp

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

/** True when [uiMode] (Configuration.uiMode) reports night mode on. */
internal fun isDarkUiMode(uiMode: Int): Boolean =
    (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

/** The Material scheme for a system dark/light setting. Pure, so unit tests own it. */
internal fun preampColorScheme(darkTheme: Boolean): ColorScheme =
    if (darkTheme) darkColorScheme() else lightColorScheme()

/** Follows the system theme only. No in-app toggle, no override. */
@Composable
fun PreampTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(colorScheme = preampColorScheme(darkTheme), content = content)
}
