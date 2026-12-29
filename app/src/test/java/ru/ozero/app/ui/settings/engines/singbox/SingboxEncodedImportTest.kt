package ru.ozero.app.ui.settings.engines.singbox

import java.util.Base64
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingboxEncodedImportTest : SingboxSettingsViewModelTestFixture() {
    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private val mixed = listOf(
        "hy2://secret@hy.example:443#HY",
        "tuic://12345678-1234-1234-1234-123456789abc:secret@tuic.example:443#TUIC",
        "anytls://secret@any.example:443#AnyTLS",
        "vless://12345678-1234-1234-1234-123456789abc@bad.example:443?type=kcp#Unsupported",
    ).joinToString("\n")

    @Test
    fun `dialog imports encoded mixed profiles and filters unsupported ones`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onManualLinksFieldChanged(input = encode(mixed))
        harness.viewModel.onConfirmManualLinks()?.join()
        advanceUntilIdle()
        assertEquals(listOf(4, 5, 6), harness.profileDao.insertedProfiles.map { it.protocolType })
        assertEquals(listOf("HY", "TUIC", "AnyTLS"), harness.profileDao.insertedProfiles.map { it.name })
        assertFalse(harness.insertedGroups.single().autoUpdate)
    }

    @Test
    fun `file imports encoded mixed profiles and filters unsupported ones`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onImportFromFile(encode(mixed), "profiles.txt")
        advanceUntilIdle()
        assertEquals(listOf(4, 5, 6), harness.profileDao.insertedProfiles.map { it.protocolType })
        assertEquals("profiles", harness.insertedGroups.single().name)
        assertFalse(harness.insertedGroups.single().autoUpdate)
    }

    @Test
    fun `invalid encoded content reports parse error without inserting profiles`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onImportFromFile(encode("not a profile"), "bad.txt")
        advanceUntilIdle()
        assertEquals("parse", harness.viewModel.state.value.manualLinksError)
        assertTrue(harness.insertedGroups.isEmpty())
        assertTrue(harness.profileDao.insertedProfiles.isEmpty())
    }

    @Test
    fun `invalid encoded dialog input reports parse error without inserting profiles`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onManualLinksFieldChanged(input = encode("not a profile"))
        harness.viewModel.onConfirmManualLinks()?.join()
        advanceUntilIdle()
        assertEquals("parse", harness.viewModel.state.value.manualLinksError)
        assertTrue(harness.insertedGroups.isEmpty())
        assertTrue(harness.profileDao.insertedProfiles.isEmpty())
    }

    @Test
    fun `encoded file imports respect profile limit`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        val links = (1..2001).joinToString("\n") { index ->
            "anytls://secret@host-$index.example:443#P$index"
        }
        harness.viewModel.onImportFromFile(encode(links), "many.txt")
        advanceUntilIdle()
        assertEquals(2000, harness.profileDao.insertedProfiles.size)
    }
}
