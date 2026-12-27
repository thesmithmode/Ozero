package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.common.SharedLeafScreen
import ru.ozero.enginescore.EngineId

@Composable
internal fun SharedAutoModeScreen(
    title: String,
    backDescription: String,
    onBack: () -> Unit,
    priority: List<EngineId>?,
    onMove: (EngineId, Int) -> Unit,
    warning: String?,
    summary: String,
    up: String,
    down: String,
    modifier: Modifier = Modifier,
    saveError: String? = null,
) {
    SharedLeafScreen(
        title = title,
        onBack = onBack,
        modifier = modifier.testTag(SettingsTestTags.AUTO_MODE_SCREEN),
        backDescription = backDescription,
        snackbarHost = {
            if (saveError != null) {
                val snackbar = remember { SnackbarHostState() }
                LaunchedEffect(saveError) {
                    snackbar.showSnackbar(saveError, duration = SnackbarDuration.Indefinite)
                }
                SnackbarHost(snackbar)
            }
        },
    ) { padding ->
        if (priority != null) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                if (warning != null) item { AutoModeWarning(warning) }
                item {
                    AutoPriorityRows(
                        items = priority.filter { !it.isStub },
                        id = { it.name },
                        name = { it.displayName },
                        onMove = onMove,
                        header = null,
                        summary = summary,
                        up = up,
                        down = down,
                    )
                }
            }
        }
    }
}
