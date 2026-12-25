package ru.ozero.desktop.vpn.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class KaringLinuxExecutableTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `process identity requires the same user and resolved executable`(@TempDir directory: Path) {
        val executable = Files.writeString(directory.resolve("karing"), "fixture")
        val other = Files.writeString(directory.resolve("other"), "fixture")
        val link = Files.createSymbolicLink(directory.resolve("alias"), executable)
        val expected = executable.toRealPath()
        fun matches(user: String?, command: String?) =
            KaringLinuxExecutable.matchesLinuxProcess(expected, user, command, currentUser = "alice")

        assertTrue(matches("alice", executable.toString()))
        assertTrue(matches("alice", link.toString()))
        assertFalse(matches("bob", executable.toString()))
        assertFalse(matches(null, executable.toString()))
        assertFalse(matches("alice", null))
        assertFalse(matches("alice", other.toString()))
        assertFalse(matches("alice", directory.resolve("missing").toString()))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `executable lookup ignores relative paths and non executable files`(@TempDir directory: Path) {
        val first = Files.createDirectory(directory.resolve("first"))
        val second = Files.createDirectory(directory.resolve("second"))
        val unexecutable = Files.writeString(first.resolve("karing"), "fixture")
        val executable = Files.writeString(second.resolve("karing"), "fixture")
        Files.setPosixFilePermissions(unexecutable, PosixFilePermissions.fromString("rw-------"))
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"))

        assertEquals(
            executable.toRealPath(),
            KaringLinuxExecutable.resolveLinuxExecutable("karing", "relative:$first:$second"),
        )
        assertNull(KaringLinuxExecutable.resolveLinuxExecutable("karing", "relative:$first"))
        assertNull(KaringLinuxExecutable.resolveLinuxExecutable(unexecutable.toString(), second.toString()))
        assertEquals(executable.toRealPath(), KaringLinuxExecutable.resolveLinuxExecutable(executable.toString(), ""))
    }

    @Test
    fun `package proof requires the installed pinned binary and package owner`() {
        val executable = Path.of("/opt/karing/karing")
        fun verify(
            path: Path = executable,
            regular: Boolean = true,
            metadata: String = "install ok installed\n1.2.29+3212\namd64\n",
            owner: String = "karing: $executable",
            verification: String = "",
            secure: Boolean = true,
            legacy: Boolean = false,
            hash: String = "88f5f71dbd1573e3b288ffaa38b8520c8cfc10091c39513581d83bb49c7f13f6",
        ): Boolean = KaringLinuxExecutable.verifiedKaringDeb(
            path,
            regularFile = { regular },
            query = {
                when {
                    "-W" in it -> metadata
                    "-S" in it -> owner
                    else -> verification
                }
            },
            secureFile = { secure },
            legacyNobody = { legacy },
            sha256 = { hash },
        )

        assertTrue(verify())
        assertFalse(verify(path = Path.of("/tmp/karing")))
        assertFalse(verify(regular = false))
        assertFalse(verify(metadata = "deinstall ok config-files\n1.2.29+3212\namd64\n"))
        assertFalse(verify(owner = "other: $executable"))
        assertFalse(verify(verification = "??5?????? /opt/karing/karing\n"))
        assertTrue(verify(metadata = "install ok installed\n1.2.28+3100\namd64\n", legacy = true))
        assertFalse(verify(metadata = "install ok installed\n1.2.28+3101\namd64\n", legacy = true))
        assertFalse(verify(legacy = true, hash = "0".repeat(64)))
        assertFalse(verify(secure = false))
    }
}
