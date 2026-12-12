package ru.ozero.app.ui.logs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.enginescore.LogSanitizer
import java.io.File
import java.util.Calendar

@Composable
fun LogsScreen(
    onBack: () -> Unit,
    viewModel: LogsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    LogsScreenContent(
        state = state,
        onBack = onBack,
        onClear = viewModel::clear,
        onCopyAll = viewModel::copyAll,
        onCopyFiltered = viewModel::copyFiltered,
        onCreateFilteredFile = viewModel::createFilteredFile,
        onTagFilter = viewModel::onTagFilter,
        onLevelFilter = viewModel::onLevelFilter,
    )
}

private enum class ExportAction { COPY, SHARE }

private val EXPORT_LEVELS = LogLevel.entries.toList()

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun LogsScreenContent(
    state: LogsUiState,
    onBack: () -> Unit,
    onClear: () -> Unit,
    onCopyAll: () -> String,
    onCopyFiltered: (LogLevel) -> String,
    onCreateFilteredFile: (LogLevel, (File?) -> Unit) -> Unit,
    onTagFilter: (String) -> Unit,
    onLevelFilter: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var exportMenuAction by remember { mutableStateOf<ExportAction?>(null) }

    val separateActions = LocalDensity.current.fontScale > 1f
    val actions: @Composable () -> Unit = {
        Box {
            TextButton(
                onClick = { exportMenuAction = ExportAction.COPY },
                modifier = Modifier.testTag(LogsScreenTestTags.COPY_MENU),
            ) {
                Text(stringResource(R.string.logs_copy))
            }
            LogLevelDropdown(
                expanded = exportMenuAction == ExportAction.COPY,
                onDismissRequest = { exportMenuAction = null },
                onPick = { level ->
                    exportMenuAction = null
                    val text = if (level == LogLevel.TRACE) onCopyAll() else onCopyFiltered(level)
                    copyToClipboard(ctx, "ozero.log", text)
                },
            )
        }
        Box {
            IconButton(
                onClick = { exportMenuAction = ExportAction.SHARE },
                modifier = Modifier.testTag(LogsScreenTestTags.SHARE_MENU),
            ) {
                Icon(Icons.Default.Share, contentDescription = stringResource(R.string.logs_share_cd))
            }
            LogLevelDropdown(
                expanded = exportMenuAction == ExportAction.SHARE,
                onDismissRequest = { exportMenuAction = null },
                onPick = { level ->
                    exportMenuAction = null
                    onCreateFilteredFile(level) { file ->
                        if (file != null) shareFilteredLogFile(ctx, file)
                    }
                },
            )
        }
        IconButton(
            onClick = onClear,
            modifier = Modifier.testTag(LogsScreenTestTags.CLEAR_TOP),
        ) {
            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.logs_clear_cd))
        }
    }
    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(stringResource(R.string.logs_title)) },
                    navigationIcon = {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.testTag(LogsScreenTestTags.BACK),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.logs_back_cd),
                            )
                        }
                    },
                    actions = { if (!separateActions) actions() },
                )
                if (separateActions) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface),
                        horizontalArrangement = Arrangement.End,
                    ) { actions() }
                }
            }
        },
    ) { padding ->
        LogsBody(
            state = state,
            padding = padding,
            onTagFilter = onTagFilter,
            onLevelFilter = onLevelFilter,
            onExport = { exportMenuAction = ExportAction.SHARE },
            onClear = onClear,
        )
    }
}

@Composable
private fun LogLevelDropdown(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onPick: (LogLevel) -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest) {
        EXPORT_LEVELS.forEach { level ->
            DropdownMenuItem(
                text = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = level.name,
                            color = levelColor(level),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = levelHint(level),
                            color = OzeroPalette.Text3,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                },
                onClick = { onPick(level) },
            )
        }
    }
}

private fun levelHint(level: LogLevel): String = when (level) {
    LogLevel.TRACE -> "+ debug, info, warn, error"
    LogLevel.DEBUG -> "+ info, warn, error"
    LogLevel.INFO -> "+ warn, error"
    LogLevel.WARN -> "+ error"
    LogLevel.ERROR -> ""
}

private fun levelColor(level: LogLevel): Color = when (level) {
    LogLevel.ERROR -> OzeroPalette.StateDanger
    LogLevel.WARN -> OzeroPalette.Amber
    LogLevel.DEBUG, LogLevel.TRACE -> OzeroPalette.Text3
    LogLevel.INFO -> OzeroPalette.Aqua
}

private val LEVEL_FILTERS = listOf(FILTER_ALL, "TRACE", "DEBUG", "INFO", "WARN", "ERROR")

@Composable
private fun LogsBody(
    state: LogsUiState,
    padding: PaddingValues,
    onTagFilter: (String) -> Unit,
    onLevelFilter: (String) -> Unit,
    onExport: () -> Unit,
    onClear: () -> Unit,
) {
    val listState = rememberLazyListState()
    val filtered = state.filteredEntries

    LaunchedEffect(filtered.size) {
        if (filtered.isNotEmpty()) listState.animateScrollToItem(filtered.size - 1)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding),
    ) {
        FilterChipRow(
            items = state.availableTags,
            selected = state.tagFilter,
            onPick = onTagFilter,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        FilterChipRow(
            items = LEVEL_FILTERS,
            wrap = true,
            selected = state.levelFilter,
            onPick = onLevelFilter,
            modifier = Modifier.padding(bottom = 6.dp),
        )

        Card(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 12.dp),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF04091A)),
            border = BorderStroke(1.dp, OzeroPalette.GlassEdge),
        ) {
            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.logs_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = OzeroPalette.Text3,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    itemsIndexed(filtered, key = ::logEntryLazyKey) { _, entry ->
                        LogEntryRow(entry)
                    }
                }
            }
        }

        LogFooter(
            filtered = filtered.size,
            total = state.entries.size,
            onExport = onExport,
            onClear = onClear,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterChipRow(
    items: List<String>,
    selected: String,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    wrap: Boolean = false,
) {
    val chips: @Composable () -> Unit = {
        items.forEach { item ->
            LogFilterChip(
                label = item,
                selected = item == selected,
                onClick = { onPick(item) },
                tag = LogsScreenTestTags.filterChip(item),
            )
        }
    }
    val spacing = Arrangement.spacedBy(6.dp)
    val container = modifier.fillMaxWidth().padding(horizontal = 12.dp)
    if (wrap) {
        FlowRow(
            modifier = container,
            horizontalArrangement = spacing,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) { chips() }
    } else {
        // Tags are unbounded, so keep their row scrollable to preserve space for log entries.
        Row(container.horizontalScroll(rememberScrollState()), horizontalArrangement = spacing) {
            chips()
        }
    }
}

@Composable
private fun LogFilterChip(label: String, selected: Boolean, onClick: () -> Unit, tag: String) {
    val bg = if (selected) OzeroPalette.StateConnected else Color.Transparent
    val textColor = if (selected) OzeroPalette.Ink else OzeroPalette.Text2
    val shape = RoundedCornerShape(8.dp)
    val borderMod = if (selected) {
        Modifier
    } else {
        Modifier.border(1.dp, OzeroPalette.GlassEdge, shape)
    }
    Box(
        modifier = Modifier
            .background(bg, shape)
            .then(borderMod)
            .clickable(onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = textColor,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun LogEntryRow(entry: LogEntry) {
    val timeStr = formatLogTime(entry.timestampMs)
    val lvlColor = levelColor(entry.level)

    if (LocalDensity.current.fontScale > 1f) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(LogsScreenTestTags.logRow(entry)),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LogMetadata(text = timeStr, color = OzeroPalette.Text3)
                LogMetadata(text = entry.tag.take(12), color = OzeroPalette.Violet)
                LogMetadata(text = entry.level.name.take(5), color = lvlColor)
            }
            Text(
                text = entry.message,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = OzeroPalette.Text,
                maxLines = 4,
            )
        }
        return
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(LogsScreenTestTags.logRow(entry)),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = timeStr,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = OzeroPalette.Text3,
            modifier = Modifier.width(72.dp),
            maxLines = 1,
        )
        Text(
            text = entry.tag.take(12),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = OzeroPalette.Violet,
            modifier = Modifier.width(80.dp),
            maxLines = 1,
        )
        Text(
            text = entry.level.name.take(5),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = lvlColor,
            modifier = Modifier.width(40.dp),
            maxLines = 1,
        )
        Text(
            text = entry.message,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = OzeroPalette.Text,
            modifier = Modifier.weight(1f),
            maxLines = 2,
        )
    }
}

@Composable
private fun LogMetadata(text: String, color: Color) {
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
    )
}

private fun formatLogTime(timestampMs: Long): String {
    val cal = Calendar.getInstance()
    cal.timeInMillis = timestampMs
    return "%02d:%02d:%02d.%03d".format(
        cal.get(Calendar.HOUR_OF_DAY),
        cal.get(Calendar.MINUTE),
        cal.get(Calendar.SECOND),
        cal.get(Calendar.MILLISECOND),
    )
}

internal fun logEntryLazyKey(index: Int, entry: LogEntry): String =
    "${entry.timestampMs}_${index}_${entry.level.name}_${entry.tag}_${entry.message.take(20)}"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogFooter(
    filtered: Int,
    total: Int,
    onExport: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val separateCount = LocalDensity.current.fontScale > 1f
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        Text(
            text = stringResource(R.string.logs_footer_fmt, filtered, total),
            style = MaterialTheme.typography.labelSmall,
            color = OzeroPalette.Text3,
            fontFamily = FontFamily.Monospace,
            modifier = if (separateCount) {
                Modifier.fillMaxWidth()
            } else {
                Modifier.weight(1f).align(Alignment.CenterVertically)
            },
        )
        TextButton(
            onClick = onExport,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = Modifier.testTag(LogsScreenTestTags.EXPORT_FOOTER),
        ) {
            Text(
                text = stringResource(R.string.logs_export),
                style = MaterialTheme.typography.labelSmall,
                color = OzeroPalette.Text2,
            )
        }
        TextButton(
            onClick = onClear,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = Modifier.testTag(LogsScreenTestTags.CLEAR_FOOTER),
        ) {
            Text(
                text = stringResource(R.string.logs_clear_cd),
                style = MaterialTheme.typography.labelSmall,
                color = OzeroPalette.StateDanger,
            )
        }
    }
}

private fun shareFilteredLogFile(ctx: Context, file: File) {
    if (!file.exists()) return
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(
        Intent.createChooser(intent, ctx.getString(R.string.logs_share_chooser_title)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        },
    )
}

internal fun copyToClipboard(context: Context, label: String, text: String) {
    if (text.isBlank()) {
        Toast.makeText(context, context.getString(R.string.logs_copy_empty_toast), Toast.LENGTH_SHORT).show()
        return
    }
    val safeText = sanitizeClipboardLogText(text)
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText(label, safeText).apply {
        description.extras = PersistableBundle().apply {
            putBoolean(CLIPBOARD_SENSITIVE_EXTRA, true)
        }
    }
    cm.setPrimaryClip(clip)
    scheduleClipboardClear(cm, label, safeText)
    Toast.makeText(
        context,
        context.getString(R.string.logs_copy_done_private_toast_fmt, safeText.length),
        Toast.LENGTH_LONG,
    ).show()
}

internal fun sanitizeClipboardLogText(text: String): String = LogSanitizer.sanitize(text)

private fun scheduleClipboardClear(cm: ClipboardManager, label: String, text: String) {
    Handler(Looper.getMainLooper()).postDelayed({
        val current = cm.primaryClip
        if (current?.description?.label == label && current.itemCount == 1 && current.getItemAt(0).text == text) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip()
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }, CLIPBOARD_CLEAR_DELAY_MS)
}

private const val CLIPBOARD_SENSITIVE_EXTRA = "android.content.extra.IS_SENSITIVE"
private const val CLIPBOARD_CLEAR_DELAY_MS = 60_000L

object LogsScreenTestTags {
    const val BACK = "logs_back"
    const val COPY_MENU = "logs_copy_menu"
    const val SHARE_MENU = "logs_share_menu"
    const val CLEAR_TOP = "logs_clear_top"
    const val EXPORT_FOOTER = "logs_export_footer"
    const val CLEAR_FOOTER = "logs_clear_footer"
    private const val FILTER_PREFIX = "logs_filter_"
    private const val ROW_PREFIX = "logs_row_"

    fun filterChip(label: String): String = FILTER_PREFIX + label

    fun logRow(entry: LogEntry): String =
        ROW_PREFIX + "${entry.timestampMs}_${entry.tag}_${entry.message.take(20)}"
}
