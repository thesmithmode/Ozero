package ru.ozero.desktop.engines.masque

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopMasqueAdapterConfigValidationMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `desktop adapter rejects malformed envelope fields before probing or creating workspace`() {
        var probes = 0
        val privateRoot = directory.resolve("private")
        val adapter = DesktopMasqueAdapter(
            directory.resolve("not-installed-usque"),
            privateRoot,
            readinessProbe = {
                probes++
                true
            },
        )
        val malformedConfigs = listOf(
            "{",
            "{}",
            """{"profileJson":{} ,"transport":"H2","ipv6Enabled":false}""",
            """{"profileJson":"{}","ipv6Enabled":false}""",
            """{"profileJson":"{}","transport":4,"ipv6Enabled":false}""",
            """{"profileJson":"{}","transport":"H2"}""",
            """{"profileJson":"{}","transport":"H2","ipv6Enabled":"false"}""",
            """{"profileJson":"{}","transport":"H2","ipv6Enabled":false,"extra":true}""",
            """{"profileJson":"{}","transport":"HTTP3","ipv6Enabled":false}""",
        )

        malformedConfigs.forEach { config ->
            assertThrows(IllegalArgumentException::class.java, { adapter.start(config) }, config)
        }

        assertEquals(0, probes)
        assertEquals(false, Files.exists(privateRoot))
    }
}
