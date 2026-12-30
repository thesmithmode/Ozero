package ru.ozero.enginefptn

import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ExitNodeStrategy
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FptnEngineExitNodeTest : FptnEngineTestFixture() {

    @Test
    fun `exit node strategy exposes resolved server ip and flag source`() {
        val strategy = fptnExitNodeStrategy(
            server("Berlin").copy(countryCode = "de"),
            serverIp = "198.51.100.70",
        )

        val label = assertIs<ExitNodeStrategy.ProviderLabel>(strategy)
        assertEquals("198.51.100.70", label.ip)
        assertEquals("DE", label.countryCode)
        assertTrue(label.label.isNotBlank())
    }

    @Test
    fun `exit node strategy trims country code and omits blank server ip`() {
        val strategy = fptnExitNodeStrategy(
            server("Fallback").copy(countryCode = " us "),
            serverIp = " ",
            displayLocale = Locale.ENGLISH,
        )

        val label = assertIs<ExitNodeStrategy.ProviderLabel>(strategy)
        assertEquals("United States", label.label)
        assertEquals("US", label.countryCode)
        assertNull(label.ip)
    }

    @Test
    fun `exit node strategy falls back when country code is blank long or numeric`() {
        listOf("", " ", "USA", "1A", "U1", "u").forEach { code ->
            val strategy = fptnExitNodeStrategy(
                server("Token-$code").copy(countryCode = code),
                serverIp = null,
                displayLocale = Locale.ENGLISH,
            )

            val label = assertIs<ExitNodeStrategy.ProviderLabel>(strategy)
            assertEquals("Token-$code", label.label)
            assertNull(label.countryCode)
        }
    }

    @Test
    fun `exit node strategy falls back label when country display name is unavailable`() {
        val strategy = fptnExitNodeStrategy(
            server("Fallback").copy(countryCode = "ZZ"),
            serverIp = "203.0.113.10",
            displayLocale = Locale.ROOT,
        )

        val label = assertIs<ExitNodeStrategy.ProviderLabel>(strategy)
        assertEquals("Fallback", label.label)
        assertEquals("ZZ", label.countryCode)
    }

    @Test
    fun `authentication policies are cancellation cooperative`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginefptn/FptnEngine.kt",
        ).readText()
        val autoBody = source.substringAfter("private suspend fun authenticateAutoSelection(")
            .substringBefore("private suspend fun authenticateManualSelection(")
        val manualBody = source.substringAfter("private suspend fun authenticateManualSelection(")
            .substringBefore("private suspend fun authenticate(")
        val authenticateBody = source.substringAfter("private suspend fun authenticate(")
            .substringBefore("private data class AuthenticatedServer")

        assertTrue(
            autoBody.contains("authenticateCandidates(") &&
                manualBody.contains("currentCoroutineContext().ensureActive()"),
            "FPTN automatic and manual policies must stop at the lifecycle cancellation boundary.",
        )
        assertTrue(
            authenticateBody.contains("currentCoroutineContext().ensureActive()"),
            "FPTN single-server authentication must observe cancellation around native calls.",
        )
        assertTrue(
            authenticateBody.contains("catch (e: CancellationException)") &&
                authenticateBody.contains("throw e"),
            "FPTN authentication must not swallow coroutine cancellation as a generic auth failure.",
        )
    }

    @Test
    fun `websocket receives resolved server ip instead of token host`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginefptn/FptnEngine.kt",
        ).readText()
        val attachBody = source.substringAfter("override suspend fun attachTun(")
            .substringBefore("override suspend fun awaitReady()")
        val fallbackBody = source.substringAfter("private suspend fun authenticateCandidates(")
            .substringBefore("private suspend fun authenticate(")
        val resolverBody = source.substringAfter("private suspend fun resolveServerIp(")
            .substringBefore("private data class AuthenticatedServer")

        assertTrue(
            fallbackBody.contains("resolveServerIp(server)") &&
                source.contains("val serverIp: String"),
            "FPTN login success must carry a resolved IPv4 into the WebSocket layer.",
        )
        assertTrue(
            resolverBody.contains("InetAddress.getAllByName(server.host)") &&
                resolverBody.contains("Inet4Address"),
            "FPTN must match upstream ResolveDomain before native WebSocket, which accepts IPv4.",
        )
        assertTrue(
            attachBody.contains("serverIp = serverIp"),
            "nativeCreate must receive resolved serverIp, not raw token host.",
        )
        assertFalse(
            attachBody.contains("serverIp = server.host"),
            "Raw token host can be a DNS name; C++ wrapper parses serverIp as IPv4Address.",
        )
    }
}
