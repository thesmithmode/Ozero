package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.LanguageRow

/** Android string resource with the language name shown in the «Язык» list, per supported tag. */
internal fun desktopLanguageLabelKey(tag: String?): String = when (tag) {
    "ru" -> "settings_language_ru"
    "en" -> "settings_language_en"
    "zh-CN" -> "settings_language_zh_cn"
    "es" -> "settings_language_es"
    "ar" -> "settings_language_ar"
    "fr" -> "settings_language_fr"
    "hi" -> "settings_language_hi"
    "pt" -> "settings_language_pt"
    "id" -> "settings_language_id"
    "de" -> "settings_language_de"
    "ja" -> "settings_language_ja"
    else -> "settings_language_system"
}

internal object DesktopLanguageScreenTestTags {
    const val SCREEN = "language_screen"
    fun rowTag(tag: String?): String = "language_row_" + (tag ?: "system")
}

/** Mirrors app/.../ui/settings/LanguageScreen.kt: the same languages, order and radio rows. */
@Composable
internal fun DesktopLanguageScreen(
    currentTag: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
    saveError: String? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .selectableGroup()
            .testTag(DesktopLanguageScreenTestTags.SCREEN),
    ) {
        saveError?.let {
            Text(
                text = it,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        DesktopStrings.SUPPORTED_TAGS.map { it.ifEmpty { null } }.forEach { tag ->
            LanguageRow(
                tag = tag,
                label = desktopString(desktopLanguageLabelKey(tag)),
                currentTag = currentTag,
                rowTag = DesktopLanguageScreenTestTags.rowTag(tag),
                onSelect = onSelect,
            )
        }
    }
}
