package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.fillMaxSize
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
    rowTag: (String?) -> String = { "language_row_" + (it ?: "system") },
    leadingContent: (@Composable () -> Unit)? = null,
) {
    LazyColumn(modifier = modifier.fillMaxSize()) {
        if (leadingContent != null) item { leadingContent() }
        items(locales) { (tag, label) ->
            LanguageRow(tag, label, currentTag, rowTag(tag), onSelect)
        }
    }
}
