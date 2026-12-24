package ru.ozero.enginebyedpi

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.ByeDpiUiSettings.DesyncMethod
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ByeDpiUiArgsBuilderBoundaryTest {
    @Test
    fun `fake SNI hostname boundaries never add an invalid native argument`() {
        val label = "a".repeat(63)
        val longest = listOf(label, label, label, "b".repeat(61)).joinToString(".")
        val tooLong = longest + "b"
        for (valid in listOf("A-1.example", "$label.example", longest)) {
            val args = ByeDpiUiArgsBuilder.buildArgsOnly(
                ByeDpiUiSettings.DEFAULT.copy(desyncMethod = DesyncMethod.FAKE, fakeSni = valid),
            )
            assertEquals(listOf("-n$valid"), args.filter { it.startsWith("-n") })
        }
        for (invalid in listOf(
            "onehost", ".example.com", "example.com.", "example..com", "-bad.example", "bad-.example",
            "bad_name.example", "пример.example", "a/b.example", "bad name.example",
            "${label}b.example", tooLong,
        )) {
            val args = ByeDpiUiArgsBuilder.buildArgsOnly(
                ByeDpiUiSettings.DEFAULT.copy(desyncMethod = DesyncMethod.FAKE, fakeSni = invalid),
            )
            assertTrue(args.none { it.startsWith("-n") }, "Invalid hostname was passed to the native process")
            assertTrue(args.none { it == "--ip" || it == "-p" })
        }
    }

    @Test
    fun `zero optional settings omit native arguments without inventing a TCP or UDP fake count`() {
        val settings = ByeDpiUiSettings.DEFAULT.copy(
            maxConnections = 0, bufferSize = 0, defaultTtl = 0,
            desyncHttp = false, desyncHttps = false, desyncMethod = DesyncMethod.FAKE,
            splitPosition = 0, fakeTtl = 0, fakeSni = "", fakeOffset = 0,
            desyncUdp = true, udpFakeCount = 0,
        )
        assertEquals(listOf("-An", "-Ku", "-An"), ByeDpiUiArgsBuilder.buildArgsOnly(settings))
    }

    @Test
    fun `disordered OOB keeps the exact byte and protocol scope from Android UI`() {
        val base = ByeDpiUiSettings.DEFAULT.copy(
            desyncMethod = DesyncMethod.DISOOB, splitPosition = 3,
            desyncHttps = true, desyncHttp = false, oobChar = "",
        )
        assertEquals(
            listOf("-c512", "-b16384", "-Kt", "-q3", "-e97", "-An"),
            ByeDpiUiArgsBuilder.buildArgsOnly(base),
        )
        val firstByte = base.copy(oobChar = "zIgnored")
        assertEquals(
            listOf("-c512", "-b16384", "-Kt", "-q3", "-e122", "-An"),
            ByeDpiUiArgsBuilder.buildArgsOnly(firstByte),
        )
    }
}
