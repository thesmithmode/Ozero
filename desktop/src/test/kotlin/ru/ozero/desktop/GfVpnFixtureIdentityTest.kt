package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class GfVpnFixtureIdentityTest {
    @Test
    fun `only the exact canonical version four identity is accepted`(@TempDir dir: Path) {
        val file = dir.resolve("id")
        val id = UUID.randomUUID().toString()
        Files.writeString(file, id)
        assertEquals(id, readGfVpnFixtureUuid(file))
        val versionThree = UUID.nameUUIDFromBytes(byteArrayOf(1)).toString()
        for (invalid in listOf(id + "\n", id.dropLast(1), "x".repeat(36), versionThree, "A" + id.drop(1))) {
            Files.writeString(file, invalid)
            assertThrows(IllegalArgumentException::class.java) { readGfVpnFixtureUuid(file) }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a symlink cannot redirect a fixture read`(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("other"), UUID.randomUUID().toString())
        val link = Files.createSymbolicLink(dir.resolve("id"), file)
        assertThrows(IllegalArgumentException::class.java) { readGfVpnFixtureUuid(link) }
    }
}
