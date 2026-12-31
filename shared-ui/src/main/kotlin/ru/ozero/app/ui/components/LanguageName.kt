package ru.ozero.app.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/** Hosts without Android's script fallback can supply fonts for names in their native scripts. */
internal val LocalLanguageNameFonts = staticCompositionLocalOf<Map<String, FontFamily>> { emptyMap() }

@Composable
internal fun LanguageName(tag: String?, label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.bodyLarge,
        fontFamily = LocalLanguageNameFonts.current[tag.orEmpty()],
        modifier = Modifier.padding(start = 12.dp),
    )
}
