package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class DesktopSettingsPersistenceBoundaryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `MasterDNS revalidates mutable resolver input and limits escaped JSON before replacement`() {
        val file = directory.resolve("dns.json")
        val store = DesktopMasterDnsConfigStore(file)
        val saved = DesktopMasterDnsConfig("enabled = true", listOf("resolver.example"))
        store.save(saved)
        val resolvers = mutableListOf("resolver.example")
        val pending = DesktopMasterDnsConfig(resolvers = resolvers)
        resolvers.add("::-")
        assertThrows(IllegalArgumentException::class.java) { store.save(pending) }
        resolvers.clear()
        resolvers.addAll(List(129) { "127.0.0.1" })
        assertThrows(IllegalArgumentException::class.java) { store.save(pending) }
        val escaped = DesktopMasterDnsConfig("\n".repeat(128 * 1024))
        val failure = assertThrows(IOException::class.java) { store.save(escaped) }
        assertTrue(failure.message.orEmpty().contains("size limit"))
        assertEquals(saved, store.load())
        Files.writeString(file, """{"version":1,"configToml":"","resolvers":"127.0.0.1"}""")
        assertThrows(IOException::class.java) { store.load() }
    }

    @Test
    fun `credentials require a numeric token format version and the FPTN scheme`() {
        val file = directory.resolve("fptn.json")
        val store = DesktopFptnTokenStore(file)
        Files.writeString(file, """{"version":"1","token":"invalid"}""")
        val version = assertThrows(IOException::class.java) { store.load() }
        assertTrue(version.message.orEmpty().contains("unsupported format"))
        val failure = assertThrows(IOException::class.java) { store.save("other:confidential") }
        assertEquals("FPTN token is invalid", failure.message)
        assertEquals("""{"version":"1","token":"invalid"}""", Files.readString(file))
    }

    @Test
    fun `private settings fail closed on a filesystem without POSIX permissions or ACLs`() {
        val archive = directory.resolve("storage.zip")
        FileSystems.newFileSystem(archive, mapOf("create" to "true")).use { fs ->
            val config = fs.getPath("/settings")
            val gf = DesktopGfVpnSettingsStore(config.resolve("gf.json"))
            val failure = assertThrows(IOException::class.java) { gf.save(GfVpnV2Settings()) }
            assertTrue(failure.message.orEmpty().contains("private settings ACLs"))
            Files.list(config).use { assertEquals(0L, it.count()) }
            val policy = DesktopRoutingPolicyStore(config.resolve("rules/routing.json"))
            val denied = assertThrows(IOException::class.java) {
                policy.save(DesktopRoutingPolicyStore.defaultPolicy())
            }
            assertTrue(denied.message.orEmpty().contains("private settings ACLs"))
            assertFalse(Files.exists(config.resolve("rules/routing.json")))
        }
    }

    @Test
    fun `Windows editor rejects enabling a direct group alongside an active proxy group`() {
        val store = DesktopRoutingPolicyStore(directory.resolve("routing.json"))
        val state = DesktopRoutingEditorState(store, "Windows")
        val first = checkNotNull(state.add())
        val sources = RoutingGroupSources(domains = listOf("one.example"))
        assertTrue(state.update(first.copy(enabled = true, action = RoutingGroupAction.Auto, sources = sources)))
        val second = checkNotNull(state.add())
        val direct = second.copy(
            enabled = false,
            action = RoutingGroupAction.Direct,
            sources = RoutingGroupSources(domains = listOf("two.example")),
        )
        assertTrue(state.update(direct))
        val saved = store.loadConfig("Windows")
        assertFalse(state.setEnabled(second.id, true))
        assertEquals(DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE, state.error)
        assertEquals(saved, state.config)
        assertTrue(state.setEnabled("missing", true))
        assertEquals(saved, store.loadConfig("Windows"))
    }

    @Test
    fun `onboarding and backup flags default to false without dropping valid settings`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        assertFalse(store.onboardingPending())
        Files.writeString(path, "engineAutoPriority=" + List(100) { "WARP" }.joinToString(","))
        assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, store.load().engineAutoPriority)
        val backup = directory.resolve("backup.properties")
        Files.writeString(backup, "schemaVersion=1\nautoConnect=true\nipv6Enabled=false\nurNetworkTermsAccepted=false")
        val imported = store.importBackup(backup)
        assertTrue(imported.autoConnect)
        assertFalse(imported.ipv6Enabled)
        assertFalse(imported.urNetworkTermsAccepted)
        store.save(imported, onboardingPending = true)
        assertTrue(store.onboardingPending())
        store.save(imported)
        assertFalse(store.onboardingPending())
    }

    @Test
    fun `oversized aggregate routing rules never replace the previous policy`() {
        val store = DesktopRoutingPolicyStore(directory.resolve("policy.json"))
        val previous = DesktopRoutingPolicyStore.defaultPolicy()
        store.save(previous)
        val paths = List(128) { "/opt/" + "x".repeat(1500) + it }
        val rules = List(3) { index ->
            DesktopRoutingRule(
                id = "rule-$index",
                priority = index,
                enabled = true,
                processPaths = paths,
                action = DesktopRoutingAction.BLOCK,
            )
        }
        val failure = assertThrows(IOException::class.java) {
            store.save(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, rules))
        }
        assertEquals("Routing policy cannot be encoded", failure.message)
        assertTrue(failure.cause is IllegalArgumentException)
        assertEquals(previous, store.load())
    }

    @Test
    fun `ByeDPI requires canonical argument spacing and permits hyphens inside host labels`() {
        val args = DesktopByeDpiSettings.DEFAULT_ARGS.replaceFirst(" ", "  ")
        val failure = assertThrows(IllegalArgumentException::class.java) { DesktopByeDpiSettings(args).runtimeConfig() }
        assertTrue(failure.message.orEmpty().contains("пробелами"))
        val hosts = listOf("Node-1.example", "Node-1.example")
        assertEquals(listOf("Node-1.example"), DesktopByeDpiSettings.validateHosts(hosts))
    }

    @Test
    fun `oversized changes to a shared chain list cannot replace preferences or their backup`() {
        val store = DesktopPreferencesStore(directory.resolve("preferences.properties"))
        val backup = directory.resolve("backup.properties")
        val ids = mutableListOf("first")
        val pending = DesktopUserPreferences(singboxChainProfileIds = ids)
        store.save(pending)
        store.exportBackup(backup, pending)
        val before = Files.readString(backup)
        ids.add("x".repeat(16_384))
        val saveFailure = assertThrows(IOException::class.java) { store.save(pending) }
        val exportFailure = assertThrows(IOException::class.java) { store.exportBackup(backup, pending) }
        assertEquals("Desktop preferences file exceeds the size limit", saveFailure.message)
        assertEquals("Desktop preferences backup exceeds the size limit", exportFailure.message)
        assertEquals(listOf("first"), store.load().singboxChainProfileIds)
        assertEquals(before, Files.readString(backup))
    }
}
