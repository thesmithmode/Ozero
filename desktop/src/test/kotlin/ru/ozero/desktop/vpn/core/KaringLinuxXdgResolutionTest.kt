package ru.ozero.desktop.vpn.core

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@EnabledOnOs(OS.LINUX)
class KaringLinuxXdgResolutionTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `unset or empty environment follows the standard locations`() {
        val home = root.resolve("User Home")
        val data = listOf(home.resolve(".local/share"), Path.of("/usr/local/share"), Path.of("/usr/share"))
        val mime = listOf(home.resolve(".config"), Path.of("/etc/xdg")) + data.map { it.resolve("applications") }
        for (unset in listOf(null, "", " ")) {
            val directories = KaringLinuxAssociation.xdgDirectories(home) { unset }
            assertEquals(data, directories.data)
            assertEquals(mime, directories.mime)
        }
    }

    @Test
    fun `custom locations retain precedence spaces and unique lookup paths`() {
        val data = root.resolve("User data")
        val vendor = root.resolve("Vendor applications")
        val config = root.resolve("User configuration")
        val shared = root.resolve("Shared configuration")
        val environment = mapOf(
            "XDG_DATA_HOME" to data.toString(),
            "XDG_DATA_DIRS" to "$data:$vendor:$data",
            "XDG_CONFIG_HOME" to config.toString(),
            "XDG_CONFIG_DIRS" to "$config:$shared:${vendor.resolve("applications")}",
        )
        val directories = KaringLinuxAssociation.xdgDirectories(root, environment::get)
        assertEquals(listOf(data, vendor), directories.data)
        assertEquals(
            listOf(config, shared, vendor.resolve("applications"), data.resolve("applications")),
            directories.mime,
        )
    }

    @Test
    fun `invalid relative session locations keep the existing refusal`() {
        assertThrows(IllegalArgumentException::class.java) {
            KaringLinuxAssociation.xdgDirectories(root) { key ->
                if (key == "XDG_CONFIG_HOME") "relative-settings" else null
            }
        }
    }
}
