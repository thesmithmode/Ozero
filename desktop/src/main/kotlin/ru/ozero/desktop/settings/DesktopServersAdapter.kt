package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.ozero.app.ui.servers.ServersLabels
import ru.ozero.app.ui.servers.SharedServer
import ru.ozero.app.ui.servers.SharedServersScreen
import ru.ozero.app.ui.servers.SharedServersState

@Composable
internal fun DesktopServers(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    store: DesktopServersStore? = null,
) {
    val controller = remember(store) { DesktopServersController(store) }
    val scope = rememberCoroutineScope()
    var servers by remember(store) { mutableStateOf<List<DesktopServer>?>(null) }
    var entryId by remember(store) { mutableStateOf<String?>(null) }
    var exitId by remember(store) { mutableStateOf<String?>(null) }
    LaunchedEffect(controller) { servers = controller.load() }
    val state = servers?.let { current ->
        if (current.isEmpty()) {
            SharedServersState.Empty
        } else {
            SharedServersState.Content(
                current.map { SharedServer(it.id, it.country, it.role, it.protocol) }, entryId, exitId,
            )
        }
    } ?: SharedServersState.Loading
    val language = LocalDesktopLanguageTag.current
    val labels = ServersLabels(
        title = desktopString("servers_title"),
        back = desktopString("servers_back"),
        empty = desktopString("servers_empty"),
        entry = desktopString("servers_entry_label"),
        exit = desktopString("servers_exit_label"),
        save = desktopString("servers_save"),
        clear = desktopString("servers_clear"),
        previewTitle = desktopString("servers_preview_title"),
        previewUnset = desktopString("servers_preview_unset"),
        previewFormat = { a, b, c, d -> DesktopStrings.get("servers_preview_format", language, a, b, c, d) },
    )
    fun update(clear: Boolean) {
        val selectedEntry = entryId ?: return
        val selectedExit = exitId ?: return
        scope.launch {
            controller.update(selectedEntry, selectedExit, clear)?.let { servers = it }
        }
    }
    SharedServersScreen(
        state, labels, onBack, { entryId = it }, { exitId = it },
        { update(false) }, { update(true) }, modifier,
    )
}

internal class DesktopServersController(
    initialStore: DesktopServersStore? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val store by lazy { initialStore ?: DesktopServersStore() }
    private val mutex = Mutex()

    suspend fun load(): List<DesktopServer>? = readSafely { store.load() }

    suspend fun update(entryId: String, exitId: String, clear: Boolean): List<DesktopServer>? = readSafely {
        store.updatePair(entryId, exitId, clear)
        store.load()
    }

    // A failed read must remain distinct from a genuinely empty store, without exposing file contents.
    @Suppress("SwallowedException")
    private suspend fun readSafely(block: () -> List<DesktopServer>): List<DesktopServer>? =
        withContext(dispatcher) {
            mutex.withLock {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        }
}
