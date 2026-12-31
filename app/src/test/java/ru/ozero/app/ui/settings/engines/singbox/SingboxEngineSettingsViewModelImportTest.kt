package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coVerify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxconfig.RecoveryResult
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxEngineSettingsViewModelImportTest : SingboxSettingsViewModelTestFixture() {

    @Test
    fun `delayed invalid file does not reopen a successfully saved draft`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onShowAddManualLinksDialog(true)
        harness.viewModel.onManualLinksFieldChanged(
            input = "vless://12345678-1234-1234-1234-123456789abc@host.example.com:443?type=tcp#East",
            groupName = "mine",
        )
        val generation = harness.viewModel.manualImport.fileDialogGeneration()
        val release = CompletableDeferred<Unit>()
        val job = launch {
            release.await()
            harness.viewModel.onImportFromFile("invalid", "File.txt", generation)
        }
        harness.viewModel.onConfirmManualLinks()!!.join()
        advanceUntilIdle()
        assertEquals("mine", harness.insertedGroups.single().name)
        assertEquals("East", harness.profileDao.insertedProfiles.single().name)
        release.complete(Unit)
        job.join()
        advanceUntilIdle()
        val state = harness.viewModel.state.value
        assertFalse(state.showAddManualLinksDialog)
        assertEquals("", state.manualLinksInput)
        assertEquals("", state.manualLinksGroupName)
        assertNull(state.manualLinksError)
    }

    @Test
    fun `delayed invalid file does not replace or reopen a manual draft`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        for (cancel in listOf(false, true)) {
            val generation = harness.viewModel.manualImport.fileDialogGeneration()
            val release = CompletableDeferred<Unit>()
            val job = launch {
                release.await()
                harness.viewModel.onImportFromFile("invalid", "File.txt", generation)
            }
            harness.viewModel.onShowAddManualLinksDialog(true)
            harness.viewModel.onManualLinksFieldChanged(input = "my draft", groupName = "mine")
            if (cancel) harness.viewModel.onShowAddManualLinksDialog(false)
            harness.groupsFlow.value = listOf(group(id = if (cancel) 2 else 1, userOrder = 0))
            advanceUntilIdle()
            release.complete(Unit)
            job.join()
            advanceUntilIdle()

            val state = harness.viewModel.state.value
            assertEquals(!cancel, state.showAddManualLinksDialog)
            assertEquals(if (cancel) "" else "my draft", state.manualLinksInput)
            assertEquals(if (cancel) "" else "mine", state.manualLinksGroupName)
            if (!cancel) harness.viewModel.onShowAddManualLinksDialog(false)
        }

        harness.viewModel.onShowAddManualLinksDialog(true)
        val openGeneration = harness.viewModel.manualImport.fileDialogGeneration()
        harness.viewModel.onShowAddManualLinksDialog(false)
        harness.viewModel.onImportFromFile("invalid", "File.txt", openGeneration)
        advanceUntilIdle()
        assertFalse(harness.viewModel.state.value.showAddManualLinksDialog)

        val generation = harness.viewModel.manualImport.fileDialogGeneration()
        harness.viewModel.onImportFromFile("invalid", "File.txt", generation)
        advanceUntilIdle()
        assertTrue(harness.viewModel.state.value.showAddManualLinksDialog)
        assertEquals("invalid", harness.viewModel.state.value.manualLinksInput)
        assertEquals("File", harness.viewModel.state.value.manualLinksGroupName)
    }

    @Test
    fun `manual proxy imports through dialog and file remain recoverable and selectable`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        val tor = """{"type":"tor","port":9050}"""
        val entry = """192.0.2.1    {"ipAddress":"192.0.2.1"}""".toByteArray()
            .joinToString("") { "%02x".format(it) }
        val psiphon = """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor",""" +
            """"TargetServerEntry":"$entry"}"""

        harness.viewModel.onManualLinksFieldChanged(input = tor)
        harness.viewModel.onConfirmManualLinks()?.join()
        harness.viewModel.onImportFromFile(psiphon, "proxy.json")
        advanceUntilIdle()

        assertEquals(2, harness.profileDao.insertedProfiles.size)
        harness.profileDao.insertedProfiles.forEach { profile ->
            assertEquals(PersistedProtocol.LOCAL_PROXY.id, profile.protocolType)
            assertTrue(
                PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType) is RecoveryResult.Success,
            )
        }
        harness.profilesFlow.value.forEach { selected ->
            harness.viewModel.onProfileSelect(selected)
            advanceUntilIdle()
            assertEquals(selected.id, harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertTrue(harness.prefsFlow.value[SingboxProbeService.BEAN_KEY]!!.contentEquals(selected.beanBlob))
        }
    }

    @Test
    fun `enterprise profiles import from dialog and file with recoverable selection`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        val ike = """{"endpoints":[{"type":"ikev2-client","server":"192.0.2.1","server_port":500,
            "remote_id":"vpn.example.org","username":"identity","password":"password"}]}"""
        val open = """{"endpoints":[{"type":"openconnect","server":"https://198.51.100.2:8443",
            "tls":{"server_name":"vpn.example.org"},"username":"identity","password":"password"}]}"""

        harness.viewModel.onManualLinksFieldChanged(input = ike)
        harness.viewModel.onConfirmManualLinks()?.join()
        harness.viewModel.onImportFromFile(open, "enterprise.json")
        advanceUntilIdle()

        assertEquals(2, harness.profileDao.insertedProfiles.size)
        harness.profileDao.insertedProfiles.forEach { profile ->
            assertEquals(PersistedProtocol.ENTERPRISE_VPN.id, profile.protocolType)
            assertTrue(
                PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType) is RecoveryResult.Success,
            )
        }
        harness.profilesFlow.value.forEach { selected ->
            harness.viewModel.onProfileSelect(selected)
            advanceUntilIdle()
            assertEquals(selected.id, harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertTrue(harness.prefsFlow.value[SingboxProbeService.BEAN_KEY]!!.contentEquals(selected.beanBlob))
        }
    }

    @Test
    fun `add group dialog show and hide preserve then reset fields`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAddGroupFieldChanged(name = "Custom", url = "https://example.com")
        harness.viewModel.onAddGroupDialog(true)
        advanceUntilIdle()

        assertTrue(harness.viewModel.state.value.showAddGroupDialog)
        assertEquals("Custom", harness.viewModel.state.value.addGroupName)
        assertEquals("https://example.com", harness.viewModel.state.value.addGroupUrl)

        harness.viewModel.onAddGroupDialog(false)
        advanceUntilIdle()

        assertFalse(harness.viewModel.state.value.showAddGroupDialog)
        assertEquals("", harness.viewModel.state.value.addGroupName)
        assertEquals("", harness.viewModel.state.value.addGroupUrl)
        assertNull(harness.viewModel.state.value.addGroupError)
    }

    @Test
    fun `empty add group url sets validation error and skips insert`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAddGroupFieldChanged(name = "New group", url = "   ")
        harness.viewModel.onAddGroupConfirm()
        advanceUntilIdle()

        assertEquals("empty", harness.viewModel.state.value.addGroupError)
        assertTrue(harness.insertedGroups.isEmpty())
    }

    @Test
    fun `non-http add group url sets validation error and skips insert`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAddGroupFieldChanged(name = "Invalid", url = "ftp://example.com/sub")
        harness.viewModel.onAddGroupConfirm()
        advanceUntilIdle()

        assertEquals("invalid_url", harness.viewModel.state.value.addGroupError)
        assertTrue(harness.insertedGroups.isEmpty())
    }

    @Test
    fun `blank add group name uses generated default name`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAddGroupFieldChanged(name = "   ", url = " https://example.com/sub ")
        harness.viewModel.onAddGroupConfirm()
        advanceUntilIdle()

        assertEquals(1, harness.insertedGroups.size)
        assertEquals("Ozero-1", harness.insertedGroups.single().name)
        assertEquals("https://example.com/sub", harness.insertedGroups.single().subscriptionUrl)
        assertFalse(harness.viewModel.state.value.showAddGroupDialog)
        assertEquals("", harness.viewModel.state.value.addGroupName)
        assertEquals("", harness.viewModel.state.value.addGroupUrl)
        assertNull(harness.viewModel.state.value.addGroupError)
    }

    @Test
    fun `explicit add group name is trimmed and user order follows current groups`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 7L, userOrder = 0)))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAddGroupFieldChanged(name = "  Work  ", url = " https://example.com/work ")
        harness.viewModel.onAddGroupConfirm()
        advanceUntilIdle()

        assertEquals("Work", harness.insertedGroups.single().name)
        assertEquals("https://example.com/work", harness.insertedGroups.single().subscriptionUrl)
        assertEquals(1, harness.insertedGroups.single().userOrder)
    }

    @Test
    fun `new subscription group is appended after highest existing user order`() = runTest {
        val harness = Harness(
            initialGroups = listOf(
                group(id = 1L, userOrder = 0),
                group(id = 2L, userOrder = 10),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAddGroupFieldChanged(name = "Tail", url = "https://example.com/tail")
        harness.viewModel.onAddGroupConfirm()
        advanceUntilIdle()

        assertEquals(11, harness.insertedGroups.single().userOrder)
    }

    @Test
    fun `manual links dialog show and hide preserve then reset fields`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onShowAddMenu(true)
        harness.viewModel.onManualLinksFieldChanged(input = "vless://id@host:443?type=tcp", groupName = "Manual")
        harness.viewModel.onShowAddManualLinksDialog(true)
        advanceUntilIdle()

        assertTrue(harness.viewModel.state.value.showAddManualLinksDialog)
        assertFalse(harness.viewModel.state.value.showAddMenu)
        assertEquals("vless://id@host:443?type=tcp", harness.viewModel.state.value.manualLinksInput)
        assertEquals("Manual", harness.viewModel.state.value.manualLinksGroupName)

        harness.viewModel.onShowAddManualLinksDialog(false)
        advanceUntilIdle()

        assertFalse(harness.viewModel.state.value.showAddManualLinksDialog)
        assertEquals("", harness.viewModel.state.value.manualLinksInput)
        assertEquals("", harness.viewModel.state.value.manualLinksGroupName)
        assertNull(harness.viewModel.state.value.manualLinksError)
    }

    @Test
    fun `empty manual links input sets validation error and invalid input clears on edit`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onManualLinksFieldChanged(input = "   ")
        harness.viewModel.onConfirmManualLinks()?.join()
        advanceUntilIdle()

        assertEquals("empty", harness.viewModel.state.value.manualLinksError)

        harness.viewModel.onManualLinksFieldChanged(
            input = "vless://12345678-1234-1234-1234-123456789abc@host.example.com:443?type=tcp",
        )
        advanceUntilIdle()

        assertNull(harness.viewModel.state.value.manualLinksError)
    }

    @Test
    fun `invalid manual links input sets parse error and skips insert`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onManualLinksFieldChanged(input = "not-a-link")
        harness.viewModel.onConfirmManualLinks()?.join()
        advanceUntilIdle()

        assertEquals("parse", harness.viewModel.state.value.manualLinksError)
        assertTrue(harness.insertedGroups.isEmpty())
        assertTrue(harness.profileDao.insertedProfiles.isEmpty())
    }

    @Test
    fun `blank manual links group name uses generated default name and server fallback`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onManualLinksFieldChanged(
            input = "vless://12345678-1234-1234-1234-123456789abc@host.example.com:443?type=tcp",
            groupName = "   ",
        )
        harness.viewModel.onConfirmManualLinks()?.join()
        advanceUntilIdle()

        assertEquals(1, harness.insertedGroups.size)
        assertEquals("Ozero-1", harness.insertedGroups.single().name)
        assertFalse(harness.insertedGroups.single().autoUpdate)
        assertEquals(1, harness.profileDao.insertedProfiles.size)
        assertEquals("Server 1", harness.profileDao.insertedProfiles.single().name)
        assertFalse(harness.viewModel.state.value.showAddManualLinksDialog)
        assertEquals("", harness.viewModel.state.value.manualLinksInput)
        assertEquals("", harness.viewModel.state.value.manualLinksGroupName)
        assertNull(harness.viewModel.state.value.manualLinksError)
    }

    @Test
    fun `manual import preserves named servers and numbers unnamed entries in display order`() = runTest {
        val harness = Harness(initialPreferences = mutablePreferencesOf(sortOrderKey to -1))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        val base = "vless://12345678-1234-1234-1234-123456789abc@"
        harness.viewModel.onManualLinksFieldChanged(
            groupName = "  Local  ",
            input = "${base}first.example:443?type=tcp#East\n${base}second.example:443?type=tcp",
        )

        harness.viewModel.onConfirmManualLinks()?.join()
        advanceUntilIdle()

        assertEquals("Local", harness.insertedGroups.single().name)
        assertEquals(listOf("East", "Server 2"), harness.profileDao.insertedProfiles.map { it.name })
        assertEquals(SortOrder.BY_LATENCY, harness.viewModel.state.value.sortOrder)
        assertEquals(-1, harness.prefsFlow.value[sortOrderKey])
    }

    @Test
    fun `import from file with invalid text opens manual dialog with filename default`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onImportFromFile("not a proxy link", "Imported.txt")
        advanceUntilIdle()

        assertTrue(harness.viewModel.state.value.showAddManualLinksDialog)
        assertEquals("not a proxy link", harness.viewModel.state.value.manualLinksInput)
        assertEquals("Imported", harness.viewModel.state.value.manualLinksGroupName)
        assertEquals("parse", harness.viewModel.state.value.manualLinksError)
    }

    @Test
    fun `import from file invalid text without filename uses blank group name and truncates input`() = runTest {
        val harness = Harness()
        val text = "x".repeat(2_100)
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onImportFromFile(text, null)
        advanceUntilIdle()

        assertTrue(harness.viewModel.state.value.showAddManualLinksDialog)
        assertEquals(2_000, harness.viewModel.state.value.manualLinksInput.length)
        assertEquals("", harness.viewModel.state.value.manualLinksGroupName)
        assertEquals("parse", harness.viewModel.state.value.manualLinksError)
    }

    @Test
    fun `failed file import preserves existing groups until the user corrects the links`() = runTest {
        val existing = group(id = 7L, userOrder = 2)
        val harness = Harness(initialGroups = listOf(existing))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onImportFromFile("invalid", "Region.txt")
        advanceUntilIdle()
        assertTrue(harness.insertedGroups.isEmpty())
        assertTrue(harness.profileDao.insertedProfiles.isEmpty())
        assertEquals("parse", harness.viewModel.state.value.manualLinksError)
        assertEquals(listOf(existing), harness.viewModel.state.value.groups)

        val link = "vless://12345678-1234-1234-1234-123456789abc@host.example.com:443?type=tcp#East"
        harness.viewModel.onManualLinksFieldChanged(input = link)
        harness.viewModel.onConfirmManualLinks()?.join()
        advanceUntilIdle()
        assertEquals("Region", harness.insertedGroups.single().name)
        assertEquals("East", harness.profileDao.insertedProfiles.single().name)
        assertNull(harness.viewModel.state.value.manualLinksError)
    }

    @Test
    fun `import from file with no usable display name creates a named group with valid profiles`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onImportFromFile(
            "vless://12345678-1234-1234-1234-123456789abc@host.example.com:443?type=tcp#Imported",
            ".txt",
        )
        advanceUntilIdle()

        assertEquals("Ozero-1", harness.insertedGroups.single().name)
        assertEquals(1, harness.profileDao.insertedProfiles.size)
        assertEquals("Imported", harness.profileDao.insertedProfiles.single().name)
    }

    @Test
    fun `import appends after the highest order and numbers unnamed supported profiles only`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 7L, userOrder = 8), group(id = 8L, userOrder = 2)),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        val base = "vless://12345678-1234-1234-1234-123456789abc@"
        val links = listOf(
            "${base}first.example:443?type=tcp#First",
            "${base}unsupported.example:443?type=kcp",
            "${base}last.example:443?type=tcp",
        )

        harness.viewModel.onImportFromFile(links.joinToString("\n"), "Region.list.txt")
        advanceUntilIdle()

        val inserted = harness.insertedGroups.single()
        assertEquals(9, inserted.userOrder)
        assertEquals("Region.list", inserted.name)
        assertEquals(listOf("First", "Server 2"), harness.profileDao.insertedProfiles.map { it.name })
        assertEquals(listOf(0, 1), harness.profileDao.insertedProfiles.map { it.userOrder })
    }

    @Test
    fun `import from file caps profiles inserted from huge input`() = runTest {
        val harness = Harness()
        val links = (1..2_001).joinToString("\n") { index ->
            "vless://12345678-1234-1234-1234-${index.toString().padStart(12, '0')}" +
                "@host-$index.example.com:443?type=tcp#P$index"
        }
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onImportFromFile(links, "huge.txt")
        advanceUntilIdle()

        assertEquals("huge", harness.insertedGroups.single().name)
        assertEquals(2_000, harness.profileDao.insertedProfiles.size)
    }

    @Test
    fun `bulk refresh updates only remote sources and never marks local imports as failed`() = runTest {
        val local = group(id = 3L, userOrder = 2).copy(subscriptionUrl = "", autoUpdate = false)
        val node = profile(id = 10L, groupId = local.id, name = "Imported", userOrder = 0)
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0), group(id = 2L, userOrder = 1), local),
            initialProfiles = listOf(node),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onRefresh()
        advanceUntilIdle()

        coVerify(exactly = 1) { harness.rawUpdater.refresh(match { it.id == 1L }) }
        coVerify(exactly = 1) { harness.rawUpdater.refresh(match { it.id == 2L }) }
        harness.viewModel.onRefresh(local.id)
        advanceUntilIdle()
        coVerify(exactly = 0) { harness.rawUpdater.refresh(match { it.id == local.id }) }
        assertEquals(local.lastAttemptAt, harness.groupDao.getById(local.id)?.lastAttemptAt)
        assertEquals(listOf(node.id), harness.profileDao.getByGroupId(local.id).map { it.id })
        assertFalse(local.id in harness.viewModel.state.value.groupRefreshErrors)
        assertTrue(harness.viewModel.state.value.isRefreshing.isEmpty())
    }

    @Test
    fun `manual import maps all supported protocols to protocol types`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onImportFromFile(
            """
                vless://12345678-1234-1234-1234-123456789abc@vless.example.com:443?type=tcp#VLESS
                $vmessLink
                trojan://secret@trojan.example.com:443#Trojan
                ss://YWVzLTI1Ni1nY206c2VjcmV0@ss.example.com:8388#SS
            """.trimIndent(),
            "protocols.txt",
        )
        advanceUntilIdle()

        assertEquals("protocols", harness.insertedGroups.single().name)
        assertFalse(harness.insertedGroups.single().autoUpdate)
        assertEquals(listOf(0, 1, 2, 3), harness.profileDao.insertedProfiles.map { it.protocolType })
    }

    @Test
    fun `file import without a name appends a local group after existing subscription orders`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 7L, userOrder = 10)))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onImportFromFile(
            "vless://12345678-1234-1234-1234-123456789abc@host.example.com:443?type=tcp#Imported",
            null,
        )
        advanceUntilIdle()

        val imported = harness.insertedGroups.single()
        assertEquals("Ozero-2", imported.name)
        assertEquals("", imported.subscriptionUrl)
        assertFalse(imported.autoUpdate)
        assertEquals(11, imported.userOrder)
        assertEquals("Imported", harness.profileDao.insertedProfiles.single().name)
        assertEquals(
            harness.groupsFlow.value.single { it.name == imported.name }.id,
            harness.profileDao.insertedProfiles.single().groupId,
        )
    }

    @Test
    fun `add group field updates are partial and preserve previous values`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAddGroupFieldChanged(name = "First")
        harness.viewModel.onAddGroupFieldChanged(url = "https://example.com/sub")
        advanceUntilIdle()

        assertEquals("First", harness.viewModel.state.value.addGroupName)
        assertEquals("https://example.com/sub", harness.viewModel.state.value.addGroupUrl)
    }

    @Test
    fun `manual links group name update preserves parse error and input update clears it`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onManualLinksFieldChanged(input = "broken")
        harness.viewModel.onConfirmManualLinks()?.join()
        harness.viewModel.onManualLinksFieldChanged(groupName = "Manual group")
        advanceUntilIdle()

        assertEquals("parse", harness.viewModel.state.value.manualLinksError)
        assertEquals("Manual group", harness.viewModel.state.value.manualLinksGroupName)

        harness.viewModel.onManualLinksFieldChanged(input = "still broken")
        advanceUntilIdle()

        assertNull(harness.viewModel.state.value.manualLinksError)
        assertEquals("Manual group", harness.viewModel.state.value.manualLinksGroupName)
    }

    @Test
    fun `add menu toggles independently from dialogs`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onShowAddMenu(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.state.value.showAddMenu)

        harness.viewModel.onShowAddManualLinksDialog(true)
        advanceUntilIdle()
        assertFalse(harness.viewModel.state.value.showAddMenu)
        assertTrue(harness.viewModel.state.value.showAddManualLinksDialog)

        harness.viewModel.onShowAddMenu(true)
        harness.viewModel.onShowAddMenu(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.state.value.showAddMenu)
    }
}
