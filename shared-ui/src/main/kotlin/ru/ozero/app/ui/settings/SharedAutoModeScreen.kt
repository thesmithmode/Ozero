package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.common.SharedLeafScreen

@Composable
internal fun <T> SharedAutoModeScreen(
    title: String,
    backDescription: String,
    onBack: () -> Unit,
    priority: List<T>?,
    id: (T) -> String,
    name: (T) -> String,
    onMove: (T, Int) -> Unit,
    warning: String?,
    summary: String,
    up: String,
    down: String,
    modifier: Modifier = Modifier,
    before: @Composable () -> Unit = {},
    after: @Composable () -> Unit = {},
) {
    SharedLeafScreen(
        title = title,
        onBack = onBack,
        modifier = modifier.testTag(SettingsTestTags.AUTO_MODE_SCREEN),
        backDescription = backDescription,
    ) { padding ->
        if (priority != null) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                item { before() }
                if (warning != null) item { AutoModeWarning(warning) }
                item {
                    AutoPriorityRows(
                        items = priority,
                        id = id,
                        name = name,
                        onMove = onMove,
                        header = null,
                        summary = summary,
                        up = up,
                        down = down,
                    )
                }
                item { after() }
            }
        }
    }
}
