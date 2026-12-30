package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.shared.routing.RoutingListField
import ru.ozero.shared.routing.routingEditorText

private const val MAX_PROCESS_ROWS = 30

@Composable
internal fun DesktopProcessFields(
    draft: DesktopRoutingGroupDraft,
    runningProcesses: () -> List<DesktopRunningProcess>,
    onDraftChange: (DesktopRoutingGroupDraft) -> Unit,
) {
    val languageTag = LocalDesktopLanguageTag.current
    RoutingListField(routingEditorText("process_name", languageTag), draft.processNames) {
        onDraftChange(draft.copy(processNames = it))
    }
    RoutingListField(routingEditorText("process_path", languageTag), draft.processPaths) {
        onDraftChange(draft.copy(processPaths = it))
    }
    RoutingListField(routingEditorText("process_uid", languageTag), draft.userIds) {
        onDraftChange(draft.copy(userIds = it))
    }
    ProcessPicker(draft, runningProcesses, onDraftChange)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProcessPicker(
    draft: DesktopRoutingGroupDraft,
    runningProcesses: () -> List<DesktopRunningProcess>,
    onDraftChange: (DesktopRoutingGroupDraft) -> Unit,
) {
    var pickerOpen by remember(draft.original.id) { mutableStateOf(false) }
    var processes by remember(draft.original.id) { mutableStateOf<List<DesktopRunningProcess>?>(null) }
    var failed by remember(draft.original.id) { mutableStateOf(false) }
    var processQuery by remember(draft.original.id) { mutableStateOf("") }
    LaunchedEffect(draft.original.id, pickerOpen) {
        if (pickerOpen) {
            try {
                processes = runInterruptible(Dispatchers.IO) { runningProcesses() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Routing", "Read running processes", failure)
                failed = true
            }
        }
    }
    TextButton(onClick = {
        processes = null
        failed = false
        pickerOpen = !pickerOpen
    }) {
        Text(desktopString(if (pickerOpen) "desktop_process_hide" else "desktop_process_pick"))
    }
    if (pickerOpen && processes == null) {
        Text(desktopString(if (failed) "desktop_process_load_failed" else "a11y_loading"))
    }
    processes?.let { list ->
        OutlinedTextField(
            value = processQuery,
            onValueChange = { processQuery = it },
            label = { Text(desktopString("desktop_process_search")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val selected = draft.selectedProcesses
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { processQuery = "" }, enabled = processQuery.isNotEmpty()) {
                Text(desktopString("desktop_process_search_reset"))
            }
            TextButton(
                onClick = { onDraftChange(draft.copy(processNames = "")) },
                enabled = selected.isNotEmpty(),
            ) { Text(desktopString("desktop_process_selection_clear")) }
        }
        Text(desktopString("desktop_process_selected_count", selected.size))
        selected.forEach { name ->
            TextButton(
                onClick = { onDraftChange(draft.copy(processNames = (selected - name).joinToString("\n"))) },
                modifier = Modifier.testTag("desktop_routing_selected_process_$name"),
            ) {
                Checkbox(checked = true, onCheckedChange = null)
                Text(name)
            }
        }
        val query = processQuery.trim()
        val filtered = list.filter {
            it.name !in selected &&
                (it.name.contains(query, ignoreCase = true) || it.path.contains(query, ignoreCase = true))
        }
        filtered.take(MAX_PROCESS_ROWS).forEach { process ->
            TextButton(onClick = { onDraftChange(draft.toggleProcess(process)) }) {
                Checkbox(checked = false, onCheckedChange = null)
                Text("${process.name} — ${process.path}")
            }
        }
        if (filtered.isEmpty()) Text(desktopString("desktop_process_no_results"), color = OzeroDesktopPalette.Text2)
    }
}
