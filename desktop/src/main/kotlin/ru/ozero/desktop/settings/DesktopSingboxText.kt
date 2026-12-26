package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable

/** Desktop-only labels use English when the selected language has no dedicated translation. */
@Composable
@ReadOnlyComposable
internal fun desktopSingboxText(russian: String, english: String): String =
    if (LocalDesktopLanguageTag.current.startsWith("ru", ignoreCase = true)) russian else english
