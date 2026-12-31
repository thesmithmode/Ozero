package ru.ozero.app.ui.logs

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.app.logging.LogBuffer
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.logging.LogcatReader
import ru.ozero.app.logging.UnifiedLogFileParser
import ru.ozero.app.logging.UnifiedLogger
import ru.ozero.enginescore.LogSanitizer
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.formatRouteLogEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext

internal const val FILTER_ALL = "Все"

data class LogsUiState(
    val fileSize: Long = 0L,
    val filePath: String = "",
    val entries: List<LogEntry> = emptyList(),
    val tagFilter: String = FILTER_ALL,
    val levelFilter: String = FILTER_ALL,
) {
    val availableTags: List<String> = buildList {
        add(FILTER_ALL)
        entries.map { it.tag }.distinct().sorted().forEach { add(it) }
    }

    val filteredEntries: List<LogEntry> = entries.filter { entry ->
        val tagOk = tagFilter == FILTER_ALL || entry.tag == tagFilter
        val levelOk = if (levelFilter == FILTER_ALL) {
            true
        } else {
            val minLevel = LogLevel.entries.firstOrNull { it.name == levelFilter }
            minLevel == null || entry.level.severity >= minLevel.severity
        }
        tagOk && levelOk
    }
}

@HiltViewModel
class LogsViewModel @Inject constructor(
    @Suppress("UnusedPrivateMember") private val buffer: LogBuffer,
    private val reader: LogcatReader,
) : ViewModel() {

    internal var ioContext: CoroutineContext = Dispatchers.IO

    private val _refresh = MutableStateFlow(0L)
    val refresh: StateFlow<Long> = _refresh.asStateFlow()

    private val _tagFilter = MutableStateFlow(FILTER_ALL)
    private val _levelFilter = MutableStateFlow(FILTER_ALL)

    val uiState: StateFlow<LogsUiState> = combine(
        fileEntriesFlow(),
        _tagFilter,
        _levelFilter,
        fileStateFlow(),
    ) { entries: List<LogEntry>, tag: String, level: String, fs: Pair<Long, String> ->
        LogsUiState(
            fileSize = fs.first,
            filePath = fs.second,
            entries = entries,
            tagFilter = tag,
            levelFilter = level,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = LogsUiState(),
    )

    fun onTagFilter(tag: String) {
        _tagFilter.value = tag
    }

    fun onLevelFilter(level: String) {
        _levelFilter.value = level
    }

    fun copyAll(routeEvents: List<RouteLogEvent> = emptyList()): String =
        exportText(LogLevel.TRACE, routeEvents, includeUnparsed = true)

    fun copyFiltered(minLevel: LogLevel, routeEvents: List<RouteLogEvent> = emptyList()): String =
        exportText(minLevel, routeEvents)

    private fun exportText(
        minLevel: LogLevel,
        routeEvents: List<RouteLogEvent>,
        includeUnparsed: Boolean = false,
    ): String {
        val text = UnifiedLogger.read()
        val filtered = if (includeUnparsed) text else UnifiedLogFileParser.filterByLevel(text, minLevel)
        val routeLines = if (minLevel.severity <= LogLevel.INFO.severity) {
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            routeEvents.joinToString("") { event ->
                "${dateFormat.format(Date(event.timestampMs))} INFO [route] route: ${formatRouteLogEvent(event)}\n"
            }
        } else {
            ""
        }
        val separator = if (filtered.isNotEmpty() && !filtered.endsWith('\n') && routeLines.isNotEmpty()) "\n" else ""
        return sanitizeExportLogText(filtered + separator + routeLines)
    }

    fun createFilteredFile(
        minLevel: LogLevel,
        routeEvents: List<RouteLogEvent> = emptyList(),
        onReady: (File?) -> Unit,
    ) {
        viewModelScope.launch(ioContext) {
            val file = runCatching {
                val filtered = exportText(minLevel, routeEvents)
                if (filtered.isBlank()) return@runCatching null
                val src = UnifiedLogger.file() ?: return@runCatching null
                val dir = src.parentFile ?: return@runCatching null
                val out = File(dir, "ozero_${minLevel.name.lowercase()}.log")
                out.writeText(filtered)
                out
            }.getOrNull()
            withContext(Dispatchers.Main) { onReady(file) }
        }
    }

    fun clear() {
        if (_tagFilter.value == "route") _tagFilter.value = FILTER_ALL
        viewModelScope.launch(ioContext) {
            reader.clearAll()
            UnifiedLogger.clear()
            _refresh.update { previous -> maxOf(System.currentTimeMillis(), previous + 1L) }
        }
    }

    internal fun closeForTest() {
        onCleared()
    }

    private fun fileEntriesFlow() = flow {
        var lastSize = -1L
        var lastRefresh = -1L
        var cached = emptyList<LogEntry>()
        while (true) {
            val refresh = _refresh.value
            val size = withContext(ioContext) { UnifiedLogger.fileSize() }
            if (size != lastSize || refresh != lastRefresh) {
                lastSize = size
                lastRefresh = refresh
                cached = withContext(ioContext) {
                    UnifiedLogFileParser.parseAll(UnifiedLogger.readTail())
                }
            }
            emit(cached)
            delay(POLL_INTERVAL_MS)
        }
    }

    private fun fileStateFlow() = flow {
        while (true) {
            val pair = withContext(ioContext) {
                Pair(UnifiedLogger.fileSize(), UnifiedLogger.file()?.absolutePath.orEmpty())
            }
            emit(pair)
            delay(POLL_INTERVAL_MS)
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val POLL_INTERVAL_MS = 500L
    }
}

internal fun sanitizeExportLogText(text: String): String =
    text.split('\n').joinToString("\n") { LogSanitizer.sanitize(it) }

internal fun LogsUiState.withRouteEvents(events: List<ru.ozero.enginescore.RouteLogEvent>): LogsUiState =
    copy(
        tagFilter = if (tagFilter == "route" && events.isEmpty() && tagFilter !in availableTags) {
            FILTER_ALL
        } else {
            tagFilter
        },
        entries = entries + events.map { event ->
            LogEntry(
                timestampMs = event.timestampMs,
                level = LogLevel.INFO,
                tag = "route",
                pid = 0,
                message = ru.ozero.enginescore.formatRouteLogEvent(event),
            )
        },
    )
