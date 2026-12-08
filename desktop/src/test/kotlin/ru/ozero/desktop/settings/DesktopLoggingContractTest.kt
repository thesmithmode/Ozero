package ru.ozero.desktop.settings

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopLoggingContractTest {
    @Test
    fun `production desktop sources do not write directly to stderr`() {
        val sourceRoot = File(locateRepoRoot(), "desktop/src/main/kotlin")
        val violations = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> CONSOLE_ERROR_OUTPUT.containsMatchIn(file.readText()) }
            .map { it.relativeTo(sourceRoot).path.replace('\\', '/') }
            .toList()

        assertEquals(emptyList<String>(), violations, "Production desktop code must report failures through its logger")
    }

    private fun locateRepoRoot(): File {
        var directory = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            if (File(directory, "settings.gradle.kts").isFile) return directory
            directory = directory.parentFile ?: return@repeat
        }
        error("Repository root not found from ${System.getProperty("user.dir")}")
    }

    private companion object {
        val CONSOLE_ERROR_OUTPUT = Regex("System\\.err|printStackTrace\\(\\s*System\\.err")
    }
}
