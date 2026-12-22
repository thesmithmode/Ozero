package ru.ozero.desktop.vpn.core

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KaringLinuxExecutableTest {
    @Test
    fun `package proof requires the installed pinned binary and package owner`() {
        val executable = Path.of("/opt/karing/karing")
        val digest = "88f5f71dbd1573e3b288ffaa38b8520c8cfc10091c39513581d83bb49c7f13f6"
        fun verify(
            path: Path = executable,
            regular: Boolean = true,
            metadata: String = "install ok installed\n1.2.28+3100\namd64\n",
            owner: String = "karing: $executable",
            hash: String = digest,
        ): Boolean = KaringLinuxExecutable.verifiedKaringDeb(
            path,
            regularFile = { regular },
            query = { if ("-W" in it) metadata else owner },
            sha256 = { hash },
        )

        assertTrue(verify())
        assertFalse(verify(path = Path.of("/tmp/karing")))
        assertFalse(verify(regular = false))
        assertFalse(verify(metadata = "install ok installed\n1.2.28+3101\namd64\n"))
        assertFalse(verify(metadata = "install ok installed\n1.2.28+3100\narm64\n"))
        assertFalse(verify(owner = "other: $executable"))
        assertFalse(verify(hash = "0".repeat(64)))
    }
}
