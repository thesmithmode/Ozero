package ru.ozero.app.ui.settings

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** The language choices and ordering supplied by the platform host. */
@Composable
fun LanguageList(
    locales: List<Pair<String?, String>>,
    currentTag: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
    saveError: String? = null,
) {
    LazyColumn(modifier = modifier) {
        if (saveError != null) item { SettingsError(saveError) }
        items(locales) { (tag, label) ->
            LanguageRow(tag, label, currentTag, LanguageScreenTestTags.rowTag(tag), onSelect)
        }
    }
}
