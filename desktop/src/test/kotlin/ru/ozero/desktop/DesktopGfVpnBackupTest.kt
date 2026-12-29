package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.shared.routingui.RoutingPresets

internal class DesktopGfVpnBackupTest : MainOrchestrationFixture() {
    private val gf = setOf(BackupCategory.GFVPN)
    private val settings = GfVpnV2Settings(
        manualLinks = "fixture-link", subscriptionUrls = listOf("https://fixture.invalid/sub"),
        backendSpec = "https://fixture.invalid/api", backendApiKey = "test-key-only",
        selection = "test-node", cachedLinks = listOf(GfVpnCachedLink("fixture-link", "test-source", "DE")),
        lastRefreshMs = 123,
    )
    private val standard = DesktopBackupData(DesktopUserPreferences(), emptyList(), gfVpnSettings = settings)
    private val password = "not-a-production-password".toCharArray()

    @Test
    fun `old defaults exclude gfVPN while explicit archives preserve complete private configuration`() {
        val legacy = DesktopBackupArchive.encrypt(standard, password)
        assertEquals(9, legacy[4].toInt())
        assertNull(DesktopBackupArchive.decrypt(legacy, password).gfVpnSettings)
        assertFalse(standard.toString().contains(settings.backendApiKey))
        val routes = RoutingPresets.fullTunnel().copy(privateDirect = false)
        for (set in listOf(gf, BackupCategory.entries.toSet())) {
            val bytes = DesktopBackupArchive.encrypt(standard.copy(categories = set, routingConfig = routes), password)
            assertEquals(13, bytes[4].toInt())
            val data = DesktopBackupArchive.decrypt(bytes, password)
            assertEquals(set, data.categories)
            assertEquals(settings, data.gfVpnSettings)
            assertEquals(if (BackupCategory.CORE in set) routes else null, data.routingConfig)
            assertFalse(data.toString().contains(settings.manualLinks))
        }
    }

    @Test
    fun `gfVPN only restore updates actual store and UI without touching core and absent archives preserve settings`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val local = settings.copy(selection = "before", backendApiKey = "old-test-only")
            val other = DesktopUserPreferences(ipv6Enabled = true)
            state.gfVpnSettingsStore.save(local)
            state.preferencesStore.save(other)
            val chosen = standard.copy(categories = gf)
            val fromDisk = DesktopBackupArchive.decrypt(DesktopBackupArchive.encrypt(chosen, password), password)
            state.applyDesktopRestore(state.restoreDesktopBackup(fromDisk, gf, onboardingImport = false))
            assertEquals(settings, state.gfVpnSettingsStore.savedSettings(strictBackup = true))
            assertEquals(settings, state.gfVpnSettings)
            assertEquals(other, state.preferencesStore.load())
            val without = chosen.copy(gfVpnSettings = null)
            val absent = DesktopBackupArchive.decrypt(DesktopBackupArchive.encrypt(without, password), password)
            val preserved = state.restoreDesktopBackup(absent, gf, onboardingImport = false)
            state.applyDesktopRestore(preserved)
            assertEquals(settings, state.gfVpnSettings)
            assertEquals(settings, state.gfVpnSettingsStore.load())
            val more = gf + BackupCategory.MASQUE
            val missing = state.restoreDesktopBackup(absent, more, onboardingImport = false).summary(more).render("ru")
            assertEquals(
                "В файле нет сохранённых настроек gfVPN; текущие настройки gfVPN не изменены. " +
                    "Нет в файле: Профиль и транспорт WARP (MASQUE).",
                missing,
            )
            assertEquals(
                "В файле нет сохранённых настроек gfVPN; текущие настройки gfVPN не изменены.",
                preserved.summary(gf).render("ru"),
            )
        }
    }

    @Test
    fun `actual multi-store restore reverts original gfVPN bytes or removes a newly written file on later failure`() {
        val routePath = home.resolve("test-route.json")
        val routingStore = DesktopRoutingPolicyStore(routePath)
        DesktopAppTestFixture(home, routingPolicyStore = routingStore).use { fixture ->
            val state = fixture.contentState()
            Files.createDirectory(routePath)
            val data = standard.copy(categories = gf + BackupCategory.CORE, routingConfig = RoutingPresets.fullTunnel())
            for (previous in listOf(null, byteArrayOf(1, 2, 3, -1))) {
                state.gfVpnSettingsStore.restoreSnapshot(previous)
                assertThrows(DesktopBackupStoreWriteException::class.java) {
                    state.restoreDesktopBackup(data, data.categories, onboardingImport = false)
                }
                if (previous == null) {
                    assertNull(state.gfVpnSettingsStore.snapshot())
                } else {
                    assertArrayEquals(previous, state.gfVpnSettingsStore.snapshot())
                }
            }
        }
    }

    @Test
    fun `malformed portable sections are rejected before being exported or imported`() {
        val file = home.resolve("strict-gfvpn.json")
        val store = DesktopGfVpnSettingsStore(file)
        assertNull(store.savedSettings(strictBackup = true))
        val changes: List<(JSONObject) -> Unit> = listOf(
            { it.remove("backendApiKey") }, { it.put("version", 2) }, { it.put("lastRefreshMs", -1) },
            { it.put("lastRefreshMs", "1") }, { it.put("backendSpec", 1) },
            { it.put("subscriptionUrls", JSONArray().put(12)) }, { it.put("cachedLinks", "no") },
            { it.put("cachedLinks", JSONArray().put(JSONObject().put("link", "a"))) },
            { it.getJSONArray("cachedLinks").getJSONObject(0).put("country", 12) },
            { it.getJSONArray("cachedLinks").getJSONObject(0).put("extra", true) },
            { it.put("extra", true) }, { it.put("lastRefreshIncomplete", "true") },
        )
        for (change in changes) {
            val json = DesktopGfVpnSettingsStore.encode(settings)
            change(json)
            Files.writeString(file, json.toString())
            assertThrows(IOException::class.java) { store.savedSettings(strictBackup = true) }
        }
        Files.write(file, byteArrayOf(-1))
        assertThrows(IOException::class.java) { store.savedSettings(strictBackup = true) }
        store.save(settings)
        assertEquals(settings, store.savedSettings(strictBackup = true))
    }

    @Test
    fun `short retry state survives local reload but does not alter portable archive schema`() {
        val store = DesktopGfVpnSettingsStore(home.resolve("gfvpn-retry.json"))
        val incomplete = settings.copy(lastRefreshIncomplete = true)
        store.save(incomplete)
        assertEquals(incomplete, store.load())
        assertEquals(incomplete, store.savedSettings(strictBackup = true))
        val bytes = DesktopBackupArchive.encrypt(standard.copy(categories = gf, gfVpnSettings = incomplete), password)
        assertEquals(settings, DesktopBackupArchive.decrypt(bytes, password).gfVpnSettings)
        assertFalse(DesktopGfVpnSettingsStore.encode(incomplete).has("lastRefreshIncomplete"))
    }
}
