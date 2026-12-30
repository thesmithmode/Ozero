package ru.ozero.desktop

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack

internal class DesktopCyberportalImportActionsTest : MainDesktopActionFixture() {
    @Test
    fun `Android storage error exists in every supported language`() {
        DesktopStrings.SUPPORTED_TAGS.filter { it.isNotEmpty() }.forEach { language ->
            assertTrue(DesktopStrings.getExact("singbox_manual_links_error_storage", language).isNotBlank())
        }
    }

    @Test
    fun `storage failure keeps input and uses the Android storage error`() {
        val pack = CyberportalPack("CP-001", "One", "${CyberportalCatalog.ORIGIN}/CP-001")
        var completed = false
        val state = desktop
        blockWrites(DesktopPaths.current.subscriptions()) {
            runBlocking {
                withContext(Dispatchers.Main) {
                    state.importCyberportalCatalog({ true }, { completed = true }) { listOf(pack) }
                }
            }
            awaitUi { addSubscriptionError != null }
            val language = DesktopStrings.resolveTag(desktop.userPreferences.languageTag)
            assertEquals(
                DesktopStrings.get("singbox_manual_links_error_storage", language), desktop.addSubscriptionError,
            )
            assertFalse(completed)
            assertTrue(desktop.subscriptionGroups.isEmpty())
        }
    }

    @Test
    fun `late responses cannot commit and current import merges concurrent changes`() = runBlocking {
        val pack = CyberportalPack("CP-001", "One", "${CyberportalCatalog.ORIGIN}/CP-001")
        val stale = CompletableDeferred<List<CyberportalPack>>()
        var generation = 1
        var completed = false
        withContext(Dispatchers.Main) {
            desktop.importCyberportalCatalog({ generation == 1 }, { completed = true }) { stale.await() }
            generation = 2
            stale.complete(listOf(pack))
        }
        withContext(Dispatchers.Main) { kotlinx.coroutines.yield() }
        assertTrue(desktop.subscriptionGroups.isEmpty())
        assertFalse(completed)
        val response = CompletableDeferred<List<CyberportalPack>>()
        val added = cachedSource("Concurrent")
        val removedPack = CyberportalPack("CP-002", "Removed", "${CyberportalCatalog.ORIGIN}/CP-002")
        val removed = DesktopSubscriptionGroup("removed", removedPack.label, removedPack.url)
        withContext(Dispatchers.Main) {
            desktop.subscriptionGroups = listOf(removed)
            desktop.subscriptionStore.save(listOf(removed))
            desktop.importCyberportalCatalog({ generation == 2 }, { completed = true }) { response.await() }
            desktop.subscriptionGroups = listOf(added)
            desktop.subscriptionStore.save(listOf(added))
            response.complete(listOf(pack, removedPack))
        }
        awaitUi { completed }
        assertEquals(listOf(added.url, pack.url), desktop.subscriptionStore.load().map { it.url })
        withContext(Dispatchers.Main) {
            completed = false
            desktop.importCyberportalCatalog({ true }, { completed = true }) { throw IOException() }
        }
        awaitUi { addSubscriptionError != null }
        assertFalse(completed)
        assertEquals(listOf(added.url, pack.url), desktop.subscriptionStore.load().map { it.url })
    }
}
