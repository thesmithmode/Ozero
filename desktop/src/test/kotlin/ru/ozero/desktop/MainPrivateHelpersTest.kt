package ru.ozero.desktop

import ru.ozero.desktop.session.trafficSessionPhase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.nio.file.Files
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

class MainPrivateHelpersTest {
    @Test
    fun `owned sing-box resources close engine before runtime and preserve both failures`() {
        val events = mutableListOf<String>()
        val engineFailure = IllegalStateException("engine")
        val runtimeFailure = IllegalArgumentException("runtime")

        val wrapper = assertThrows(IllegalStateException::class.java) {
            invokeMainHelper(
                "closeOwnedSingboxResources",
                {
                    events += "engine"
                    throw engineFailure
                },
                {
                    events += "runtime"
                    throw runtimeFailure
                },
            )
        }

        assertEquals(listOf("engine", "runtime"), events)
        assertEquals("The sing-box proxy runtime did not close cleanly", wrapper.message)
        assertEquals(engineFailure, wrapper.cause)
        assertEquals(listOf(runtimeFailure), engineFailure.suppressed.toList())
    }

    @Test
    fun `owned sing-box resources close runtime even when engine close succeeds`() {
        val events = mutableListOf<String>()

        invokeMainHelper("closeOwnedSingboxResources", { events += "engine" }, { events += "runtime" })

        assertEquals(listOf("engine", "runtime"), events)
    }

    @Test
    fun `healthcheck stage appends complete stage records and tolerates write errors`() {
        val path = Files.createTempFile("health-stage", ".log")
        try {
            invokeMainHelper("appendWindowsHealthcheckStage", path, "main-entered")
            invokeMainHelper("appendWindowsHealthcheckStage", path, "service-ready")
            assertEquals(
                "main-entered${System.lineSeparator()}service-ready${System.lineSeparator()}",
                Files.readString(path),
            )

            invokeMainHelper("appendWindowsHealthcheckStage", path.resolve("missing"), "ignored")
            assertEquals(2, Files.readAllLines(path).size)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `ByeDPI sing-box chain setup reports deterministic failure for each startup option combination`() {
        val profile = profile(1080, listOf("upstream.example"))
        val cases = listOf(
            ChainOptions(bypassLan = false, consentHandover = false, ipv6Enabled = false),
            ChainOptions(bypassLan = true, consentHandover = false, ipv6Enabled = true),
            ChainOptions(bypassLan = false, consentHandover = true, ipv6Enabled = true),
            ChainOptions(bypassLan = true, consentHandover = true, ipv6Enabled = false),
        )

        cases.forEach { options ->
            val runtime = DesktopPolicyRuntime(DesktopRoutingPolicyStore())
            try {
                val outcome = invokeChainSetup(profile, runtime, options)
                assertTrue(outcome is DesktopEngineStartOutcome.Failed, options.toString())
                assertTrue((outcome as DesktopEngineStartOutcome.Failed).message.isNotBlank())
            } finally {
                runtime.close()
            }
        }
    }

    @Test
    fun `traffic session phase maps every controller state`() {
        val cases = mapOf(
            DesktopVpnController.State.ACTIVE_UNVERIFIED to DesktopTrafficSessionPhase.ACTIVE,
            DesktopVpnController.State.VERIFIED to DesktopTrafficSessionPhase.ACTIVE,
            DesktopVpnController.State.STOPPING to DesktopTrafficSessionPhase.STOPPING,
            DesktopVpnController.State.STOPPED to DesktopTrafficSessionPhase.STOPPED,
            DesktopVpnController.State.FAILED to DesktopTrafficSessionPhase.FAILED,
            DesktopVpnController.State.STARTING to DesktopTrafficSessionPhase.STARTING,
        )

        cases.forEach { (state, expected) ->
            assertEquals(expected, state.trafficSessionPhase())
        }
    }

    @Test
    fun `MasterDNS helper strips only a single numeric port suffix`() {
        val cases = mapOf(
            "resolver.example:443" to "resolver.example",
            "resolver.example:tls" to "resolver.example:tls",
            "resolver.example:443:extra" to "resolver.example:443:extra",
            "[2001:db8::1]:443" to "[2001:db8::1]:443",
            "192.0.2.1:53" to "192.0.2.1",
            "resolver.example:0" to "resolver.example",
            "resolver.example:-1" to "resolver.example:-1",
            "resolver.example: 443" to "resolver.example: 443",
            "resolver.example:53 " to "resolver.example:53 ",
            "resolver.example" to "resolver.example",
            "resolver.example:" to "resolver.example",
        )

        cases.forEach { (input, expected) ->
            assertEquals(expected, invokeMainHelper("masterDnsResolverHost", input))
        }
    }

    @Test
    fun `sing box selection id is stable across source ordering and excludes unrelated profile text`() {
        val first = profile(
            1080,
            listOf("alpha.example", "beta.example"),
            metadata = "one",
            username = "alice",
            password = "secret-one",
        )
        val reordered = profile(
            1080,
            listOf("beta.example", "alpha.example"),
            metadata = "two",
            username = "bob",
            password = "secret-two",
        )

        val firstId = selectionId(first)

        assertEquals(firstId, selectionId(first))
        assertEquals(firstId, selectionId(reordered))
        assertTrue(firstId.matches(Regex("sb-[0-9a-f]{48}")))
        assertEquals(51, firstId.length)
        assertTrue(firstId.none { it.isWhitespace() })
    }

    @Test
    fun `sing box selection id changes with listen port or upstream identity`() {
        val baseline = selectionId(profile(1080, listOf("alpha.example")))

        assertNotEquals(baseline, selectionId(profile(1081, listOf("alpha.example"))))
        assertNotEquals(baseline, selectionId(profile(1080, listOf("beta.example"))))
    }

    private fun profile(
        port: Int,
        upstreams: List<String>,
        metadata: String = "",
        username: String = "",
        password: String = "",
    ): SingboxDesktopProfile {
        val inbounds = JSONArray().put(
            JSONObject()
                .put("type", "socks")
                .put("listen", "127.0.0.1")
                .put("listen_port", port),
        )
        val outbounds = JSONArray().apply {
            upstreams.forEach { host ->
                put(
                    JSONObject()
                        .put("type", "socks")
                        .put("server", host)
                        .put("server_port", 443)
                        .put("username", username)
                        .put("password", password),
                )
            }
        }
        return SingboxDesktopProfile.parse(
            JSONObject()
                .put("metadata", metadata)
                .put("inbounds", inbounds)
                .put("outbounds", outbounds)
                .toString(),
        )
    }

    private fun selectionId(profile: SingboxDesktopProfile): String =
        invokeMainHelper("desktopSelectionId", profile) as String

    private fun invokeChainSetup(
        profile: SingboxDesktopProfile,
        runtime: DesktopPolicyRuntime,
        options: ChainOptions,
    ): DesktopEngineStartOutcome {
        val method = Class.forName("ru.ozero.desktop.MainKt").declaredMethods
            .single { it.name == "startByeDpiSingboxChainWithOutcome" }
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val future = method.invoke(
            null,
            profile,
            runtime,
            options.bypassLan,
            "{\"socksPort\":0}",
            emptyList<Any>(),
            options.consentHandover,
            options.ipv6Enabled,
            "1.1.1.1",
        ) as java.util.concurrent.CompletableFuture<DesktopEngineStartOutcome>
        return future.join()
    }

    private data class ChainOptions(
        val bypassLan: Boolean,
        val consentHandover: Boolean,
        val ipv6Enabled: Boolean,
    )

    private fun invokeMainHelper(name: String, vararg arguments: Any): Any? {
        val owner = Class.forName("ru.ozero.desktop.MainKt")
        val method = owner.declaredMethods.single { it.name == name }
        method.isAccessible = true
        return try {
            method.invoke(null, *arguments)
        } catch (failure: java.lang.reflect.InvocationTargetException) {
            throw failure.targetException
        }
    }
}
