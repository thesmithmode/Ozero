package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.desktopSurfaceTextButtonColors
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

private val ENGINE_ORDER =
    listOf("BYEDPI", "URNETWORK", "WARP", "MASTERDNS", "SINGBOX", "FPTN", "OPERA", "TGWSS", "MASQUE", "GFVPN")

internal const val DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG = "desktop-traffic-stats-list"

@Composable
internal fun DesktopTrafficStatsScreen(
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    sessions: List<DesktopTrafficSession>,
    liveWarpSnapshot: DesktopWarpConnection.Snapshot,
    liveEngineId: String? = null,
    error: String? = null,
    onDeleteSession: (String) -> Unit = {},
    onClearSessions: () -> Unit = {},
) {
    var timeframe by remember { mutableStateOf(DesktopTrafficTimeframe.WEEK) }
    var engineFilter by remember { mutableStateOf(emptySet<String>()) }
    var sessionsExpanded by remember { mutableStateOf(false) }
    var sessionSort by remember { mutableStateOf(DesktopSessionSort.TIME_DESC) }
    val nowMs = remember(sessions, timeframe, engineFilter, sessionSort) { System.currentTimeMillis() }
    val stats = remember(sessions, timeframe, engineFilter, sessionSort, nowMs) {
        DesktopTrafficStatsModel.build(sessions, timeframe, engineFilter, sessionSort, nowMs)
    }

    val chartHeight = if (LocalDensity.current.fontScale > 1f) 216.dp else 180.dp
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp).testTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (liveWarpSnapshot.state in setOf(
                DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                DesktopWarpConnection.State.VERIFIED,
            )
        ) {
            item {
                if (liveWarpSnapshot.receivedBytes != null && liveWarpSnapshot.sentBytes != null) {
                    LiveTrafficRow(liveWarpSnapshot.receivedBytes, liveWarpSnapshot.sentBytes)
                } else {
                    val status = LocalDesktopSessionStatus.current
                    val message = when {
                        status == null ->
                            "Текущий WARP-сеанс подключён, но runtime этой платформы " +
                                "не предоставляет доступные счётчики трафика."
                        liveWarpSnapshot.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED ->
                            "Проверка подключения WARP… Счётчики трафика недоступны."
                        else -> "WARP · $status. Счётчики трафика недоступны."
                    }
                    TrafficInfoCard(message)
                }
            }
        }
        if (liveEngineId != null && !liveEngineId.equals("WARP", ignoreCase = true)) {
            item {
                TrafficInfoCard(
                    "Сеанс ${liveEngineId.uppercase(Locale.ROOT)} активен; доступна длительность, " +
                        "но runtime не предоставляет счётчики трафика.",
                )
            }
        }
        error?.let { message -> item { TrafficInfoCard(message) } }
        item { TrafficCounterScopeNote() }
        item {
            TimeframeRow(timeframe) { selected ->
                timeframe = selected
                engineFilter = emptySet()
            }
        }
        if (stats.availableEngines.size > 1) {
            item {
                EngineFilterRow(
                    engines = stats.availableEngines,
                    selected = engineFilter,
                    onToggle = { engine ->
                        engineFilter = toggleEngineFilter(engineFilter, engine)
                    },
                    onClear = { engineFilter = emptySet() },
                )
            }
        }
        item { SummaryRow(stats) }
        trafficCoverageNotes(stats)
        if (stats.chartBuckets.size >= 2) {
            item {
                TrafficLineChart(
                    stats = stats,
                    timeframe = timeframe,
                    modifier = Modifier.fillMaxWidth().height(chartHeight),
                )
            }
            item {
                ChartLegend(
                    engineIds = stats.chartLines.keys.filter { it != DesktopTrafficStatsModel.ALL_ENGINES },
                    showAll = stats.chartLines.size > 2,
                )
            }
        }
        if (stats.engineSummaries.size > 1) item { EngineBreakdown(stats.engineSummaries) }
        item {
            SessionsHeader(
                sessions = stats.sessions,
                expanded = sessionsExpanded,
                sort = sessionSort,
                onToggle = { sessionsExpanded = !sessionsExpanded },
                onSortSelect = { sessionSort = it },
                onClear = onClearSessions,
            )
        }
        if (sessionsExpanded) {
            if (stats.sessions.isEmpty()) {
                item { TrafficInfoCard("Нет сохранённых сессий за выбранный период.") }
            } else {
                items(stats.sessions, key = DesktopTrafficSession::id) { session ->
                    SessionCard(session) { onDeleteSession(session.id) }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun TrafficCounterScopeNote() {
    TrafficInfoCard(
        "Объёмы учитывают только сохранённые runtime-счётчики: WARP, суммарный " +
            "трафик Linux policy-TUN-сессии и отдельный ByeDPI. В policy-TUN-сессию " +
            "могут входить маршруты FPTN и URnetwork; разбивки по маршрутам нет.",
    )
}

@Composable
private fun TimeframeRow(current: DesktopTrafficTimeframe, onSelect: (DesktopTrafficTimeframe) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DesktopTrafficTimeframe.entries.forEach { timeframe ->
            FilterChip(
                selected = timeframe == current,
                onClick = { onSelect(timeframe) },
                label = { Text(timeframeLabel(timeframe)) },
                colors = FilterChipDefaults.filterChipColors(),
            )
        }
    }
}

@Composable
private fun EngineFilterRow(
    engines: List<String>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        engines.forEach { engine ->
            val color = engineColor(engine)
            FilterChip(
                selected = engine in selected,
                onClick = { onToggle(engine) },
                label = { Text(engine) },
                leadingIcon = { Surface(Modifier.size(8.dp), CircleShape, color, content = {}) },
                colors = FilterChipDefaults.filterChipColors(),
            )
        }
        if (selected.isNotEmpty()) {
            TextButton(onClick = onClear, colors = desktopSurfaceTextButtonColors()) {
                Text("Сбросить фильтры")
            }
        }
    }
}

@Composable
private fun AdaptiveTrafficRow(
    arrangement: Arrangement.Horizontal = Arrangement.SpaceBetween,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (LocalDensity.current.fontScale > 1f || maxWidth < 360.dp) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                content()
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = arrangement,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                content()
            }
        }
    }
}

@Composable
private fun SummaryRow(stats: DesktopTrafficStats) {
    AdaptiveTrafficRow(Arrangement.spacedBy(16.dp)) {
        Text(
            "↓ ${formatTrafficBytes(stats.totalRxBytes)}",
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Aqua,
        )
        Text(
            "↑ ${formatTrafficBytes(stats.totalTxBytes)}",
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Amber,
        )
        Text(
            "${stats.sessionCount} сессий",
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text3,
        )
    }
}

@Composable
private fun LiveTrafficRow(receivedBytes: Long, sentBytes: Long) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Текущий WARP-сеанс", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
        AdaptiveTrafficRow(Arrangement.spacedBy(12.dp)) {
            Text("↓ ${formatTrafficBytes(receivedBytes)}", color = OzeroDesktopPalette.Aqua)
            Text("↑ ${formatTrafficBytes(sentBytes)}", color = OzeroDesktopPalette.Amber)
        }
    }
}

@Composable
private fun TrafficLineChart(
    stats: DesktopTrafficStats,
    timeframe: DesktopTrafficTimeframe,
    modifier: Modifier = Modifier,
) {
    val allColor = OzeroDesktopPalette.Text
    val chartGridColor = OzeroDesktopPalette.Text3
    val chartColorByEngine = stats.chartLines.keys.associateWith { engine -> engineColor(engine) }
    val dataMax = stats.chartLines.values.flatten().maxOrNull()?.toDouble() ?: 0.0
    val niceMax = niceMaximum(dataMax)
    val largeText = LocalDensity.current.fontScale > 1f
    val axisWidth = if (largeText) 56.dp else 44.dp
    val axes = if (largeText) 3 else 5
    val axisLabels = (axes downTo 0).map { formatTrafficBytes((niceMax * it / axes).toLong()) }
    val labels = visibleChartLabels(chartLabels(stats.chartBuckets, timeframe), largeText)
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(modifier = modifier.padding(8.dp)) {
            Row(modifier = Modifier.weight(1f)) {
                Column(
                    modifier = Modifier.width(axisWidth).fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End,
                ) {
                    axisLabels.forEach { label ->
                        Text(label, fontSize = 8.sp, lineHeight = 9.sp, color = OzeroDesktopPalette.Text3)
                    }
                }
                Spacer(Modifier.width(4.dp))
                Canvas(Modifier.weight(1f).fillMaxHeight()) {
                    val width = size.width
                    val height = size.height
                    val linePx = 1.dp.toPx()
                    for (i in 1 until axes) {
                        val y = height * i / axes.toFloat()
                        drawLine(chartGridColor.copy(alpha = 0.2f), Offset(0f, y), Offset(width, y), linePx)
                    }
                    drawRect(chartGridColor.copy(alpha = 0.3f), style = Stroke(width = linePx))
                    if (stats.chartBuckets.size < 2 || niceMax <= 0.0) return@Canvas
                    val step = width / (stats.chartBuckets.size - 1)
                    stats.chartLines.forEach { (engine, values) ->
                        val path = Path()
                        values.forEachIndexed { index, value ->
                            val x = index * step
                            val y = height - ((value.toDouble() / niceMax).coerceIn(0.0, 1.0) * height).toFloat()
                            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(
                            path,
                            if (engine == DesktopTrafficStatsModel.ALL_ENGINES) {
                                allColor
                            } else {
                                chartColorByEngine.getValue(engine)
                            },
                            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter),
                        )
                    }
                }
            }
            ChartTimeLabels(labels, axisWidth)
        }
    }
}

@Composable
private fun ChartLegend(engineIds: List<String>, showAll: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showAll) LegendItem(OzeroDesktopPalette.Text, "Все")
        engineIds.forEach { LegendItem(engineColor(it), it) }
    }
}

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(Modifier.size(8.dp), CircleShape, color, content = {})
        Text(label, style = MaterialTheme.typography.labelSmall, color = OzeroDesktopPalette.Text2)
    }
}

@Composable
private fun EngineBreakdown(summaries: List<DesktopTrafficEngineSummary>) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            summaries.forEachIndexed { index, summary ->
                if (index > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp), color = OzeroDesktopPalette.Line)
                AdaptiveTrafficRow {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(Modifier.size(8.dp), CircleShape, engineColor(summary.engineId), content = {})
                        Text(summary.engineId, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "↓ ${formatTrafficBytes(summary.rxBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = OzeroDesktopPalette.Aqua,
                        )
                        Text(
                            "↑ ${formatTrafficBytes(summary.txBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = OzeroDesktopPalette.Amber,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionsHeader(
    sessions: List<DesktopTrafficSession>,
    expanded: Boolean,
    sort: DesktopSessionSort,
    onToggle: () -> Unit,
    onSortSelect: (DesktopSessionSort) -> Unit,
    onClear: () -> Unit,
) {
    var showClearConfirm by remember { mutableStateOf(false) }
    AdaptiveTrafficRow {
        TextButton(onClick = onToggle, colors = desktopSurfaceTextButtonColors()) {
            Text(
                "${if (expanded) "⌃" else "⌄"} История сессий" +
                    "${if (sessions.isNotEmpty()) " (${sessions.size})" else ""}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (sessions.isNotEmpty()) {
                    TextButton(onClick = {
                        showClearConfirm = true
                    }, colors = desktopSurfaceTextButtonColors()) {
                        Text("Очистить", color = OzeroDesktopPalette.StateDanger)
                    }
                }
                SessionSortMenu(sort, onSortSelect)
            }
        }
    }
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Очистить историю сессий?") },
            text = { Text("Все завершённые сессии будут удалены из истории.") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    onClear()
                }) {
                    Text("Очистить", color = OzeroDesktopPalette.StateDanger)
                }
            },
            dismissButton = { TextButton(onClick = { showClearConfirm = false }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun SessionSortMenu(current: DesktopSessionSort, onSelect: (DesktopSessionSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, colors = desktopSurfaceTextButtonColors()) {
            Text("↕ Сортировка")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DesktopSessionSort.entries.forEach { sort ->
                DropdownMenuItem(
                    text = { Text("${if (sort == current) "✓ " else "    "}${sortLabel(sort)}") },
                    onClick = {
                        onSelect(sort)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SessionCard(session: DesktopTrafficSession, onDelete: () -> Unit) {
    val date =
        remember(session.startedAt) {
            SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(session.startedAt))
        }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.Ink2),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "$date · ${session.engineId} · ${formatDuration(session.durationMs)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                val traffic = if (session.hasTraffic) {
                    "↓ ${formatTrafficBytes(session.rxBytes!!)}   ↑ ${formatTrafficBytes(session.txBytes!!)}"
                } else {
                    "Счётчики трафика для этой сессии недоступны"
                }
                Text(traffic, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
                if (session.status == DesktopSessionStatus.FAILED) {
                    Text(
                        "Сеанс завершился с ошибкой или приложение было закрыто.",
                        style = MaterialTheme.typography.labelSmall,
                        color = OzeroDesktopPalette.Amber,
                    )
                }
            }
            TextButton(
                onClick = onDelete,
                modifier = Modifier.testTag("desktop-traffic-session-delete-${session.id}"),
                colors = desktopSurfaceTextButtonColors(),
            ) {
                Text("×", color = OzeroDesktopPalette.StateDanger)
            }
        }
    }
}

@Composable
private fun TrafficInfoCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.Ink2),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

@Composable
private fun engineColor(engineId: String): Color {
    val engineColors = OzeroDesktopPalette.EngineChartColors
    val index = ENGINE_ORDER.indexOfFirst { it.equals(engineId, ignoreCase = true) }
        .takeIf { it >= 0 } ?: engineId.hashCode().and(0x7FFFFFFF).rem(engineColors.size)
    return engineColors[index % engineColors.size]
}

private fun chartLabels(buckets: List<Long>, timeframe: DesktopTrafficTimeframe): List<String> {
    if (buckets.isEmpty()) return emptyList()
    val indices = if (buckets.size <= 5) buckets.indices.toList() else (0..4).map { it * (buckets.lastIndex) / 4 }
    val pattern = when (timeframe) {
        DesktopTrafficTimeframe.DAY -> "HH:mm"
        DesktopTrafficTimeframe.WEEK, DesktopTrafficTimeframe.MONTH -> "dd.MM"
        DesktopTrafficTimeframe.YEAR, DesktopTrafficTimeframe.ALL -> "MM.yy"
    }
    val format = SimpleDateFormat(pattern, Locale.getDefault())
    return indices.map { format.format(Date(buckets[it])) }
}

private fun niceMaximum(value: Double): Double {
    if (value <= 0.0) return 0.0
    val power = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(value)))
    val scaled = value / power
    val step = when {
        scaled <= 1.0 -> 1.0
        scaled <= 2.0 -> 2.0
        scaled <= 5.0 -> 5.0
        else -> 10.0
    }
    return step * power
}

private fun timeframeLabel(timeframe: DesktopTrafficTimeframe): String = when (timeframe) {
    DesktopTrafficTimeframe.DAY -> "День"
    DesktopTrafficTimeframe.WEEK -> "Неделя"
    DesktopTrafficTimeframe.MONTH -> "Месяц"
    DesktopTrafficTimeframe.YEAR -> "Год"
    DesktopTrafficTimeframe.ALL -> "Всё время"
}

private fun sortLabel(sort: DesktopSessionSort): String = when (sort) {
    DesktopSessionSort.TIME_DESC -> "Сначала новые"
    DesktopSessionSort.TIME_ASC -> "Сначала старые"
    DesktopSessionSort.TRAFFIC_DESC -> "По объёму трафика"
    DesktopSessionSort.DURATION_DESC -> "По длительности"
}

private fun formatTrafficBytes(value: Long): String {
    if (value < 1024L) return "$value B"
    val units = listOf("KiB", "MiB", "GiB", "TiB", "PiB")
    var amount = value.toDouble()
    for (unit in units) {
        amount /= 1024.0
        if (amount < 1024.0 || unit == units.last()) return "%.1f %s".format(Locale.ROOT, amount, unit)
    }
    return "%.1f PiB".format(Locale.ROOT, amount)
}

private fun formatDuration(valueMs: Long): String {
    val seconds = valueMs.coerceAtLeast(0L) / 1_000L
    val hours = seconds / 3_600L
    val minutes = (seconds % 3_600L) / 60L
    val remainder = seconds % 60L
    return if (hours >
        0L
    ) {
        "%02d:%02d:%02d".format(hours, minutes, remainder)
    } else {
        "%02d:%02d".format(minutes, remainder)
    }
}

private fun LazyListScope.trafficCoverageNotes(stats: DesktopTrafficStats) {
    if (stats.measuredSessionCount == 0) {
        item {
            TrafficInfoCard(
                if (stats.sessionCount == 0) {
                    "Нет сохранённых завершённых сессий за этот период. Статистика появится после первой поддерживаемой desktop-сессии."
                } else {
                    "История содержит ${stats.sessionCount} сессий, но runtime не предоставил счётчики трафика. Объём данных не подменяется нулями."
                },
            )
        }
    } else if (stats.measuredSessionCount < stats.sessionCount) {
        item {
            TrafficInfoCard(
                "Счётчики трафика доступны для ${stats.measuredSessionCount} из ${stats.sessionCount} сессий. Для остальных runtime не предоставил данные, поэтому они не включены в объёмы.",
            )
        }
    }
}

@Composable
private fun ChartTimeLabels(labels: List<String>, axisWidth: Dp) {
    if (labels.isNotEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = axisWidth + 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            labels.forEach { label -> Text(label, fontSize = 8.sp, color = OzeroDesktopPalette.Text3) }
        }
    }
}

private fun toggleEngineFilter(current: Set<String>, engine: String): Set<String> =
    current.toMutableSet().apply { if (!add(engine)) remove(engine) }

private fun visibleChartLabels(labels: List<String>, largeText: Boolean): List<String> =
    if (largeText && labels.size > 3) {
        listOf(labels.first(), labels[labels.lastIndex / 2], labels.last())
    } else {
        labels
    }
