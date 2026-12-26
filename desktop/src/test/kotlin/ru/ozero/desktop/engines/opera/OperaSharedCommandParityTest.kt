package ru.ozero.desktop.engines.opera

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.engineopera.OperaProxyCommand
import ru.ozero.engineopera.OperaProxyConfig

class OperaSharedCommandParityTest {
    @Test
    fun `desktop preserves shared arguments and only adapts verbosity and bootstrap`() {
        val binary = Path.of("opera binary")
        val csv = Path.of("-verbosity")
        val regions = OperaDesktopRegion.entries
        val selections = OperaDesktopSelection.entries
        for (index in 0 until regions.size * selections.size * 4) {
            val region = regions[index / (selections.size * 4)]
            val selection = selections[index / 4 % selections.size]
            val manual = index / 2 % 2 == 1
            val alternate = index % 2 == 1
            val config = OperaDesktopConfig(region, selection, alternate)
            val file = csv.takeIf { manual }
            val desktop = buildDesktopOperaCommand(binary, config, 19001, file)
            val shared = OperaProxyCommand.build(
                binary.toAbsolutePath().toFile(),
                OperaProxyConfig(region, selection),
                19001,
                file?.toAbsolutePath()?.toFile(),
            ).toMutableList()
            val verbosity = shared.indexOf("-verbosity")
            assertEquals("40", shared[verbosity + 1])
            shared[verbosity + 1] = "20"
            shared += listOf(
                "-bootstrap-dns",
                if (alternate) {
                    "https://8.8.8.8/dns-query,https://8.8.4.4/dns-query"
                } else {
                    "https://1.1.1.1/dns-query,https://1.0.0.1/dns-query"
                },
            )
            if (alternate) shared += listOf("-server-selection-test-url", "https://example.com/")
            assertEquals(shared, desktop)
            assertFalse(desktop.any { it.contains("dns.quad9.net") })
            if (manual) {
                assertEquals(file?.toAbsolutePath().toString(), desktop[desktop.indexOf("-discover-csv") + 1])
                assertEquals("first", desktop[desktop.indexOf("-server-selection") + 1])
            }
        }
    }

    @Test
    fun `shared alternate and manual command remain covered without platform-specific paths`() {
        val binary = Path.of("opera")
        val csv = Path.of("endpoint.csv")
        val command = OperaProxyCommand.build(
            binary.toFile(),
            OperaProxyConfig(selection = OperaDesktopSelection.RANDOM, alternateBootstrap = true),
            65535,
            csv.toFile(),
        )
        assertEquals(binary.toAbsolutePath().toString(), command.first())
        assertEquals(csv.toAbsolutePath().toString(), command[command.indexOf("-discover-csv") + 1])
        assertEquals("first", command[command.indexOf("-server-selection") + 1])
        assertEquals("40", command[command.indexOf("-verbosity") + 1])
    }

    @Test
    fun `unexpected shared command shape fails closed`() {
        val invalid = listOf(
            listOf("opera"),
            listOf("opera", "-verbosity"),
            listOf("opera", "-verbosity", "20"),
            listOf("opera", "-verbosity", "40", "-verbosity", "40"),
            listOf("opera", "-verbosity", "40", "-bootstrap-dns", "https://resolver.example/"),
            listOf("opera", "-verbosity", "40", "-server-selection-test-url", "https://example.com/"),
        )
        invalid.forEach { command ->
            assertThrows(IllegalStateException::class.java) { adaptDesktopOperaCommand(command, false) }
        }
    }

    @Test
    fun `invalid port is rejected before constructing the shared command`() {
        for (port in listOf(-1, 0, 65536)) {
            assertThrows(IllegalArgumentException::class.java) {
                buildDesktopOperaCommand(Path.of("opera"), OperaDesktopConfig(), port, null)
            }
        }
    }
}
