package ru.ozero.app.ui.logs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.app.R
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.decodeRouteLogEvent
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.singboxprocess.SingboxEngineService
import java.io.File

@Composable
fun LogsScreen(onBack: () -> Unit, viewModel: LogsViewModel = hiltViewModel()) {
    val (routeEventState, clearRouteEvents) = rememberRouteEvents()
    val routeEvents by routeEventState
    LogsScreenWithRouteEvents(onBack, viewModel, routeEvents, clearRouteEvents)
}

@Composable
internal fun LogsScreenWithRouteEvents(
    onBack: () -> Unit,
    viewModel: LogsViewModel,
    routeEvents: List<RouteLogEvent>,
    clearRouteEvents: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    LogsScreenContent(
        state.withRouteEvents(routeEvents), onBack,
        {
            clearRouteEvents()
            viewModel.clear()
        },
        { viewModel.copyAll(routeEvents) }, { level -> viewModel.copyFiltered(level, routeEvents) },
        { level, onReady -> viewModel.createFilteredFile(level, routeEvents, onReady) },
        viewModel::onTagFilter, viewModel::onLevelFilter,
    )
}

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
    SharedLogsScreen(
        labels = SharedLogsLabels(
            title = stringResource(R.string.logs_title),
            back = stringResource(R.string.logs_back_cd),
            copy = stringResource(R.string.logs_copy),
            share = stringResource(R.string.logs_share_cd),
            clear = stringResource(R.string.logs_clear_cd),
            export = stringResource(R.string.logs_export),
            count = stringResource(R.string.logs_footer_fmt, state.filteredEntries.size, state.entries.size),
        ),
        onBack = onBack,
        state = SharedLogsState(
            entries = state.filteredEntries,
            components = state.availableTags.map { LogFilterOption(it, it, LogsScreenTestTags.filterChip(it)) },
            selectedComponent = state.tagFilter,
            levels = listOf(FILTER_ALL, "TRACE", "DEBUG", "INFO", "WARN", "ERROR")
                .map { LogFilterOption(it, it, LogsScreenTestTags.filterChip(it)) },
            selectedLevel = state.levelFilter,
            emptyLabel = stringResource(R.string.logs_empty),
        ),
        actions = SharedLogsActions(
            onComponent = onTagFilter,
            onLevel = onLevelFilter,
            onCopy = { name ->
                val level = LogLevel.valueOf(name)
                copyToClipboard(ctx, "ozero.log", if (level == LogLevel.TRACE) onCopyAll() else onCopyFiltered(level))
            },
            onShare = { name ->
                onCreateFilteredFile(LogLevel.valueOf(name)) { file ->
                    if (file != null) shareFilteredLogFile(ctx, file)
                }
            },
            onClear = onClear,
        ),
        key = ::logEntryLazyKey,
        present = { entry ->
            SharedLogsEntry(
                formatLogTime(entry.timestampMs), entry.tag, entry.level.name, entry.message,
                LogsScreenTestTags.logRow(entry),
            )
        },
    )
}

internal fun logEntryLazyKey(index: Int, entry: LogEntry): String =
    "${entry.timestampMs}_${index}_${entry.level.name}_${entry.tag}_${entry.message.take(20)}"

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

internal fun sanitizeClipboardLogText(text: String): String = sanitizeExportLogText(text)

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

@Composable
private fun rememberRouteEvents(): Pair<androidx.compose.runtime.State<List<RouteLogEvent>>, () -> Unit> {
    val context = LocalContext.current.applicationContext
    val remote = remember { mutableStateOf<ISingboxEngineProcess?>(null) }
    val scope = rememberCoroutineScope()
    val snapshots = remember(context) { RouteEventSnapshots() }
    LaunchedEffect(context) {
        var bound = false
        var bindingDied = false
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                remote.value = ISingboxEngineProcess.Stub.asInterface(binder)
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                remote.value = null
            }
            override fun onBindingDied(name: ComponentName?) {
                remote.value = null
                bindingDied = true
            }
        }
        try {
            while (isActive) {
                if (bindingDied && bound) {
                    context.unbindService(connection)
                    bound = false
                    bindingDied = false
                }
                if (!bound) {
                    bound = context.bindService(Intent(context, SingboxEngineService::class.java), connection, 0)
                }
                val version = snapshots.generation
                val current = remote.value
                val snapshot = if (current == null) {
                    emptyList()
                } else {
                    withContext(Dispatchers.IO) {
                        runCatching { current.routeEvents.mapNotNull(::decodeRouteLogEvent) }.getOrDefault(emptyList())
                    }
                }
                snapshots.update(version, snapshot)
                delay(1_000)
            }
        } finally {
            if (bound) context.unbindService(connection)
            remote.value = null
        }
    }
    return snapshots.events to {
        val current = remote.value
        snapshots.beginClear()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runCatching { current?.clearRouteEvents() } }
            } finally {
                snapshots.finishClear()
            }
        }
    }
}
