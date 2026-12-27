package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedLanguageScreen(
    locales: List<Pair<String?, String>>,
    currentTag: String?,
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
    saveError: String? = null,
) {
    Scaffold(
        modifier = modifier.testTag(LanguageScreenTestTags.SCREEN),
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag(LanguageScreenTestTags.BACK)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
                    }
                },
            )
        },
    ) { padding ->
        LanguageList(
            locales = locales,
            currentTag = currentTag,
            onSelect = onSelect,
            modifier = Modifier.fillMaxSize().padding(padding),
            saveError = saveError,
        )
    }
}

object LanguageScreenTestTags {
    const val SCREEN = "language_screen"
    const val BACK = "language_back"
    private const val ROW_PREFIX = "language_row_"
    fun rowTag(tag: String?): String = ROW_PREFIX + (tag ?: "system")
}
