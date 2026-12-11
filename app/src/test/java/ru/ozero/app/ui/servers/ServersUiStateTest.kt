package ru.ozero.app.ui.servers

import org.junit.jupiter.api.Test
import ru.ozero.corestorage.entity.ServerEntity
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServersUiStateTest {

    @Test
    fun `content resolves entry and exit only when ids exist`() {
        val state = ServersUiState.Content(
            servers = listOf(server("entry"), server("exit")),
            entryId = "entry",
            exitId = "missing",
        )

        assertEquals("entry", state.entry?.id)
        assertNull(state.exit)
        assertFalse(state.canSave)
    }

    @Test
    fun `content cannot save when either side is absent or identical`() {
        assertFalse(content(entryId = null, exitId = "exit").canSave)
        assertFalse(content(entryId = "entry", exitId = null).canSave)
        assertFalse(content(entryId = "entry", exitId = "entry").canSave)
        assertTrue(content(entryId = "entry", exitId = "exit").canSave)
    }

    @Test
    fun `content handles empty server lists and ids missing from populated list`() {
        val empty = ServersUiState.Content(emptyList(), entryId = null, exitId = null)
        val missing = ServersUiState.Content(
            servers = listOf(server("present")),
            entryId = "missing-entry",
            exitId = "missing-exit",
        )

        assertNull(empty.entry)
        assertNull(empty.exit)
        assertFalse(empty.canSave)
        assertNull(missing.entry)
        assertNull(missing.exit)
        assertFalse(missing.canSave)
    }

    @Test
    fun `canSave requires vless support on both selected servers`() {
        val servers = listOf(
            server("entry", protocol = "trojan"),
            server("exit", protocol = "vless"),
            server("vless-entry", protocol = "vless"),
            server("trojan-exit", protocol = "trojan"),
        )

        assertFalse(ServersUiState.Content(servers, "entry", "exit").canSave)
        assertFalse(ServersUiState.Content(servers, "vless-entry", "trojan-exit").canSave)
        assertTrue(ServersUiState.Content(servers, "vless-entry", "exit").canSave)
    }

    private fun content(entryId: String?, exitId: String?): ServersUiState.Content =
        ServersUiState.Content(
            servers = listOf(server("entry"), server("exit")),
            entryId = entryId,
            exitId = exitId,
        )

    private fun server(id: String, protocol: String = "vless"): ServerEntity =
        ServerEntity(
            id = id,
            country = "DE",
            role = "test",
            protocol = protocol,
            uri = "$protocol://$id",
            port = 443,
        )
}
