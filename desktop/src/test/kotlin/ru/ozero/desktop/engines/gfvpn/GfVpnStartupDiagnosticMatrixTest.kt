package ru.ozero.desktop.engines.gfvpn

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GfVpnStartupDiagnosticMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `startup reports only safe failure reasons`() {
        val cases = listOf(
            null to "неизвестная ошибка",
            "Runtime завершился при запуске: код -9" to "Runtime завершился при запуске: код -9",
            "Runtime xray отсутствует в пакете" to "Runtime xray отсутствует в пакете",
            "Истекло время ожидания SOCKS5 gfVPN" to "Истекло время ожидания SOCKS5 gfVPN",
            "Не удалось подтвердить HTTPS через runtime gfVPN" to "Не удалось подтвердить HTTPS через runtime gfVPN",
            "private endpoint credential" to "ошибка запуска runtime",
        )
        for ((message, expected) in cases) {
            val root = temp.resolve("work")
            val engine = GfVpnV2Engine(
                binaries = { throw IllegalStateException(message) },
                workingRoot = root,
                latencyProbe = GfVpnLatencyProbe { 1L },
                maxAttempts = 1,
            )
            val failure = assertThrows(IllegalStateException::class.java) {
                val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@127.0.0.1:9"
                engine.start(GfVpnV2Engine.configJson(listOf(link)))
            }
            assertEquals("Не удалось подключиться к серверу gfVPN: $expected", failure.message)
            assertNull(failure.cause)
            assertNull(engine.activeNode)
            assertTrue(Files.notExists(root))
        }
    }
}
