package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.corebackup.contract.desktopPackArchive
import ru.ozero.corebackup.contract.desktopPacks
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class AndroidGfVpnPackageTransferTest : MainDesktopActionFixture() {
    private val first = "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}/CP-001"
    private val second = "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}/CP-002"
    private val gf = setOf(BackupCategory.GFVPN)

    @Test
    fun `Android catalogue fixture is a complete desktop archive and the HTTPS alias names one package`() {
        val password = "fixture-only-pass".toCharArray()
        val bytes = desktopPackArchive(password)
        val restored = DesktopBackupArchive.decrypt(bytes, password)
        assertEquals(gf, restored.categories)
        val urls = requireNotNull(restored.gfVpnSettings).subscriptionUrls
        val seventh = "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}/CP-007"
        val alias = "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}:443/CP-002"
        assertEquals(listOf(second, seventh, alias, "https://other.invalid/CP-009"), urls)
        assertEquals(listOf(second, seventh), desktopPacks(bytes, password).map { it.url })
    }

    @Test
    fun `encrypted Desktop export exposes public packs and restores the selected Android package`() {
        val secret = "private-fixture-only"
        val password = "fixture-only-pass".toCharArray()
        val settings = GfVpnV2Settings(
            manualLinks = secret, backendApiKey = secret, selection = secret,
            subscriptionUrls = listOf(
                second, "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}:443/CP-002", first,
                "https://other.invalid/CP-007", "$first?key=$secret", GfVpnPublicSource.URL,
            ),
            cachedLinks = listOf(GfVpnCachedLink(secret, GfVpnV2Catalog.SUBSCRIPTION + first)),
        )
        val data = DesktopBackupData(DesktopUserPreferences(), emptyList(), categories = gf, gfVpnSettings = settings)
        val bytes = DesktopBackupArchive.encrypt(data, password)
        val decoded = DesktopBackupArchive.decrypt(bytes, password, gf)
        assertEquals(settings, decoded.gfVpnSettings)
        assertFalse(decoded.toString().contains(secret))
        val offer = desktopPacks(bytes, password)
        assertEquals(listOf("CP-002", "CP-001"), offer.map { it.id })
        assertFalse(offer.toString().contains(secret))
        val onlySecond = offer.single { it.id == "CP-002" }
        assertEquals(second, onlySecond.url)
        val input = home.resolve("returned.ozrb")
        Files.write(input, archive(group(42, onlySecond.url)))
        desktop.ui = DesktopAppUiOverrides()
        desktop.backupDialogLauncher = MainBackupTestDialogs(input)
        repeat(2) { restore(preview(), GfVpnV2Settings(subscriptionUrls = listOf(second))) }
        assertTrue(desktop.subscriptionStore.load().isEmpty())
        val damaged = bytes.clone().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        val error = assertThrows(IOException::class.java) { desktopPacks(damaged, password) }
        assertFalse(error.stackTraceToString().contains(secret))
        assertThrows(IOException::class.java) { desktopPacks(bytes, "another-fixture".toCharArray()) }
        for (absent in listOf(data.copy(gfVpnSettings = null), data.copy(categories = BackupCategory.standard))) {
            val archive = DesktopBackupArchive.encrypt(absent, password)
            assertTrue(desktopPacks(archive, password).isEmpty())
        }
    }

    @Test
    fun `confirmed Android packages survive repeated restore and replacement of a group URL`() {
        val custom = "https://local.invalid/sub"
        val localNode = GfVpnCachedLink("local-link", GfVpnV2Catalog.SUBSCRIPTION + custom)
        val oldNode = GfVpnCachedLink("old-link", GfVpnV2Catalog.SUBSCRIPTION + first)
        val original = GfVpnV2Settings(
            manualLinks = "manual-link", subscriptionUrls = listOf(custom, first),
            backendSpec = "https://backend.invalid/api", backendApiKey = "fixture-only",
            selection = "local-pin", cachedLinks = listOf(localNode, oldNode),
        )
        desktop.gfVpnSettingsStore.save(original)
        val preferences = desktop.userPreferences
        val input = home.resolve("android.ozrb")
        desktop.ui = DesktopAppUiOverrides()
        desktop.backupDialogLauncher = MainBackupTestDialogs(input)
        val alias = "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}:443/CP-001"
        val bytes = archive(group(42, first), group(57, second), group(62, GfVpnPublicSource.URL), group(69, alias))
        Files.write(input, bytes)
        val both = original.copy(subscriptionUrls = listOf(custom, first, second))
        repeat(2) {
            val preview = preview()
            assertTrue(BackupCategory.GFVPN in preview.available)
            assertEquals(if (it == 0) original else both, desktop.gfVpnSettingsStore.load())
            restore(preview, both)
        }

        Files.write(input, archive(group(42, second)))
        val changed = preview()
        Files.write(input, archive(group(42, first)))
        restore(changed, original.copy(subscriptionUrls = listOf(custom, second), cachedLinks = listOf(localNode)))
        assertEquals(preferences, desktop.userPreferences)
        assertTrue(desktop.subscriptionStore.load().isEmpty())
    }

    @Test
    fun `canonical Android pack preserves the local HTTPS alias and its offline node without VPN-only packs`() {
        val alias = "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}:443/CP-001"
        val links = listOf(
            "trojan://synthetic@first.example:443?security=tls#First",
            "trojan://synthetic@selected.example:443?security=tls#Selected",
        )
        val local = GfVpnV2Settings(
            subscriptionUrls = listOf(alias),
            cachedLinks = links.map { GfVpnCachedLink(it, GfVpnV2Catalog.SUBSCRIPTION + alias) },
        )
        val catalog = GfVpnV2Catalog()
        val nodes = catalog.nodes(local)
        assertEquals(links, nodes.map { it.link })
        val pinned = local.copy(selection = nodes[1].key)
        desktop.gfVpnSettingsStore.save(pinned)
        val bytes = archive(group(42, first), group(57, second).put("whenConnected", true))
        desktop.ui = DesktopAppUiOverrides()
        desktop.backupDialogLauncher = MainBackupTestDialogs(Files.write(home.resolve("android.ozrb"), bytes))
        repeat(2) {
            restore(preview(), pinned)
            val restored = desktop.gfVpnSettingsStore.load()
            assertEquals(local.cachedLinks, restored.cachedLinks)
            val restoredNodes = catalog.startNodes(restored)
            assertEquals(links, restoredNodes.map { it.link })
            assertEquals(nodes[1].key, restored.selection)
            assertEquals(links[1], GfVpnNodeSelector.filter(restoredNodes, restored.selection).single().link)
        }
    }

    @Test
    fun `standard import keeps Android groups separate from third party gfVPN catalogs`() {
        val bytes = archive(group(42, first), group(43, GfVpnPublicSource.URL))
        desktop.ui = DesktopAppUiOverrides()
        desktop.backupDialogLauncher = MainBackupTestDialogs(Files.write(home.resolve("android.ozrb"), bytes))
        val pending = preview()
        assertTrue(BackupCategory.GFVPN in pending.available)
        SwingUtilities.invokeAndWait { pending.confirm(pending.available.intersect(BackupCategory.standard)) }
        awaitUi { !desktopBackupBusy }
        assertEquals(listOf(first, GfVpnPublicSource.URL), desktop.subscriptionStore.load().map { it.url })
        assertNull(desktop.gfVpnSettingsStore.snapshot())
        assertTrue(desktop.gfVpnSettings.subscriptionUrls.isEmpty())

        val link = "vless://00000000-0000-4000-8000-000000000000@node.example.invalid:443?" +
            "encryption=none&security=tls&sni=node.example.invalid#Offline"
        SwingUtilities.invokeAndWait { desktop.importManualSingboxLinks("Offline", link) }
        runBlocking { withTimeout(10_000) { checkNotNull(desktop.singboxProfileImportJob).join() } }
        assertEquals(1, desktop.subscriptionStore.load().single { it.local }.profiles.size)
        assertNull(desktop.gfVpnSettingsStore.snapshot())
        assertTrue(desktop.gfVpnSettings.subscriptionUrls.isEmpty())
        assertTrue(desktop.gfVpnPublicPacks.isEmpty())
        assertFalse(desktop.gfVpnPublicPacksLoading)
    }

    @Test
    fun `lost packages and restricted or unrelated sources do not offer a gfVPN restore`() {
        val existing = DesktopBackupData(
            DesktopUserPreferences(), emptyList(),
            gfVpnSettings = GfVpnV2Settings(
                subscriptionUrls = listOf(first),
            )
        )
        val input = home.resolve("android.ozrb")
        val unrelated = archive(
            group(42, "https://other.invalid/CP-001"), group(43, GfVpnPublicSource.URL),
            group(44, first).put("whenConnected", true), group(45, second).put("autoUpdate", false),
        )
        for (bytes in listOf(archive(), unrelated)) {
            val document = AndroidConnectionBackup.open(Files.write(input, bytes))
            assertFalse(BackupCategory.GFVPN in document.availableCategories())
            assertThrows(NoPortableAndroidConnectionsException::class.java) { document.restore(existing, gf) }
        }
    }

    @Test
    fun `unreadable local gfVPN settings prevent replacement after preview`() {
        val input = Files.write(home.resolve("android.ozrb"), archive(group(42, second)))
        desktop.ui = DesktopAppUiOverrides()
        desktop.backupDialogLauncher = MainBackupTestDialogs(input)
        val pending = preview()
        val damaged = "{}".toByteArray()
        desktop.gfVpnSettingsStore.restoreSnapshot(damaged)
        SwingUtilities.invokeAndWait { pending.confirm(gf) }
        awaitUi { !desktopBackupBusy }
        val language = DesktopStrings.resolveTag(desktop.userPreferences.languageTag)
        assertEquals(
            DesktopStrings.get("desktop_android_backup_current_unreadable", language),
            desktop.desktopBackupMessage,
        )
        assertArrayEquals(damaged, desktop.gfVpnSettingsStore.snapshot())
    }

    private fun preview(): DesktopBackupPreview {
        var result: DesktopBackupPreview? = null
        SwingUtilities.invokeAndWait { desktop.previewDesktopBackup { result = it } }
        awaitUi { !desktopBackupBusy }
        return checkNotNull(result)
    }

    private fun restore(preview: DesktopBackupPreview, expected: GfVpnV2Settings) {
        SwingUtilities.invokeAndWait { preview.confirm(gf) }
        awaitUi { !desktopBackupBusy }
        val language = DesktopStrings.resolveTag(desktop.userPreferences.languageTag)
        assertEquals(DesktopStrings.get("desktop_android_backup_restored", language), desktop.desktopBackupMessage)
        assertEquals(expected, desktop.gfVpnSettingsStore.load())
        assertEquals(expected, desktop.gfVpnSettings)
    }

    private fun group(id: Int, url: String) =
        BackupSingbox.group(id.toLong(), "CP-001", url, false, true, 360, false, JSONArray())

    private fun archive(vararg groups: JSONObject): ByteArray {
        val singbox = JSONObject().put("groups", JSONArray(groups.toList())).put("chain", JSONArray())
        val version = AppBackupData.CURRENT_VERSION
        val source = AppBackupSerializer.deserialize("""{"version":$version,"settings":{}}""")
        return AppBackupSerializer.serializeEncrypted(source.copy(singbox = BackupSingbox(singbox.toString())))
    }
}
