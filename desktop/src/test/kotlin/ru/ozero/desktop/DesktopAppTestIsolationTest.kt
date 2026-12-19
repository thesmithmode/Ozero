package ru.ozero.desktop

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopPaths

class DesktopAppTestIsolationTest {
    @Test
    fun `app fixtures can redirect config and state to each temporary home`(@TempDir home: Path) {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assertNull(System.getenv(it), "$it would skip isolated app tests")
        }
        listOf("Linux", "Windows 11").forEach { os ->
            val paths = DesktopPaths(os, home, System.getenv())
            assertTrue(paths.preferences().startsWith(home), "$os preferences must stay in the fixture home")
            assertTrue(paths.trafficHistory().startsWith(home), "$os history must stay in the fixture home")
        }
    }
}
