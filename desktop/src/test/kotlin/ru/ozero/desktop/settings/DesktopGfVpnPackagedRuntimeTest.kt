package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnBackendSource
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

class DesktopGfVpnPackagedRuntimeTest {
    @TempDir
    lateinit var directory: Path

    private val source = "https://fixture.invalid/subscription"
    private val unavailable = "trojan://fixture@missing.example:443#Missing"
    private val admitted = "hy2://fixture@healthy.example:443#Healthy"

    private fun controller(
        opener: (String) -> ByteArrayInputStream?,
        resolve: (List<String>) -> Map<String, List<String>> = { error("Unexpected endpoint resolution") },
    ) = DesktopGfVpnController(
        store = DesktopGfVpnSettingsStore(directory.resolve("gfvpn.json")),
        catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, _ -> error("Unexpected subscription fetch") },
            GfVpnBackendSource { _, _ -> error("Unexpected provider request") },
        ),
        runtime = {
            GfVpnV2Runtime(opener, { error("Planning must not allocate a runtime") }, "Linux", "amd64")
        },
        resolveIpv4 = resolve,
        resolveDual = resolve,
    )

    @Test
    fun missingPackagedTransportsRefuseBeforeSubscriptionFetchOrWorkspaceCreation() {
        val controller = controller({ null })
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(source))
        assertFalse(controller.supported)
        assertEquals(
            GfVpnV2Runtime.MISSING_RUNTIME_MESSAGE,
            controller.validateStart(settings).exceptionOrNull()?.message,
        )
        assertEquals(
            GfVpnV2Runtime.MISSING_RUNTIME_MESSAGE,
            controller.prepareStart(settings).exceptionOrNull()?.message,
        )
    }

    @Test
    fun runtimeIsRevalidatedBeforeDeferredSubscriptionOrNativeWorkspaceAdmission() {
        var externalAccess = 0
        fun rejectExternalAccess(message: String): Nothing {
            externalAccess++
            error(message)
        }
        val openResource: (String) -> ByteArrayInputStream? = {
            if (it.endsWith("/hysteria")) ByteArrayInputStream(byteArrayOf(1)) else null
        }
        fun runtime(architecture: String) = GfVpnV2Runtime(
            openResource,
            { rejectExternalAccess("Unexpected workspace allocation") },
            "Linux",
            architecture,
        )
        var current = runtime("amd64")
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(directory.resolve("gfvpn.json")),
            catalog = GfVpnV2Catalog(
                GfVpnSubscriptionSource { _, _ -> rejectExternalAccess("Unexpected subscription fetch") },
                GfVpnBackendSource { _, _ -> rejectExternalAccess("Unexpected provider request") },
            ),
            runtime = { current },
            resolveIpv4 = { rejectExternalAccess("Unexpected endpoint resolution") },
            resolveDual = { rejectExternalAccess("Unexpected endpoint resolution") },
        )
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(source))
        assertTrue(controller.supported)
        assertTrue(controller.validateStart(settings).isSuccess)
        assertEquals(0, externalAccess)
        current = runtime("aarch64")
        assertEquals(
            GfVpnV2Runtime.UNSUPPORTED_MESSAGE,
            controller.prepareStart(settings).exceptionOrNull()?.message,
        )
        assertFalse(controller.supported)
        assertEquals(0, externalAccess)
    }

    @Test
    fun automaticAndCountrySelectionExcludeMissingTransportsBeforeResolutionAndRanking() {
        val resolved = mutableListOf<List<String>>()
        val controller = controller(
            { if (it.endsWith("/hysteria")) ByteArrayInputStream(byteArrayOf(1)) else null },
            { hosts ->
                resolved += hosts
                hosts.associateWith { listOf("192.0.2.10") }
            },
        )
        val settings = mixedSettings()
        assertTrue(controller.supported)
        assertEquals(2, controller.nodes(settings).size)
        for (selection in listOf(GfVpnNodeSelector.AUTO, "country:NL")) {
            val selected = settings.copy(selection = selection)
            assertTrue(controller.validateStart(selected).isSuccess)
            val plan = controller.prepareStart(selected, ipv6Enabled = false).getOrThrow()
            val config = JSONObject(plan.configJson)
            val links = config.getJSONArray("links")
            val countries = config.getJSONObject("countries")
            assertEquals(1, links.length())
            assertEquals(admitted, links.getString(0))
            assertEquals(selection, config.getString("selection"))
            assertEquals(1, countries.length())
            assertEquals("NL", countries.getString(controller.nodes(settings).last().key))
            assertEquals(listOf("192.0.2.10"), plan.upstreamHosts)
        }
        assertEquals(List(2) { listOf("healthy.example") }, resolved)
        assertEquals(2, controller.nodes(settings).size)
    }

    @Test
    fun manualUnavailableTransportIsNotSilentlyReplacedByAnotherServer() {
        val controller = controller({ if (it.endsWith("/hysteria")) ByteArrayInputStream(byteArrayOf(1)) else null })
        val settings = mixedSettings()
        val selected = settings.copy(selection = controller.nodes(settings).first().key)
        assertTrue(controller.validateStart(selected).isFailure)
        val failure = controller.prepareStart(selected).exceptionOrNull()
        assertEquals("Runtime gfVPN для выбранных серверов отсутствует в пакете.", failure?.message)
    }

    private fun mixedSettings() = GfVpnV2Settings(
        subscriptionUrls = listOf(source),
        cachedLinks = listOf(
            GfVpnCachedLink(unavailable, "sub:$source", "NL"),
            GfVpnCachedLink(admitted, "sub:$source", "NL"),
        ),
    )
}
