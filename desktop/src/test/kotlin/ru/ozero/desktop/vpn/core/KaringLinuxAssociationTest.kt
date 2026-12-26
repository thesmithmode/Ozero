package ru.ozero.desktop.vpn.core

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringLinuxAssociationTest {
    private val route = DesktopVpnRouteOwner("tun0", "karing", 7)
    private val official = KaringScheme.DesktopEntry(
        "/usr/share/applications/karing.desktop",
        "[Desktop Entry]\nType=Application\nName=Karing\nExec=karing %U\n",
    )

    @Test
    fun `unassociated handover requires consent official entry and package proof`() {
        fun admit(
            connect: Boolean = false,
            expected: DesktopVpnRouteOwner? = route,
            handler: () -> String = { "" },
            desktop: KaringScheme.DesktopEntry? = official,
            proof: Boolean = true,
        ) = KaringLinuxAssociation.admittedCandidate(connect, expected, handler, { desktop }, { proof })
        assertNotNull(admit())
        assertNotNull(admit(connect = true, expected = null))
        assertNull(admit(expected = null))
        assertNull(admit(handler = { "other.desktop" }))
        assertNull(admit(handler = { error("xdg unavailable") }))
        assertNull(admit(desktop = null))
        assertNull(admit(desktop = official.copy(path = "/home/user/.local/share/applications/karing.desktop")))
        assertNull(admit(desktop = official.copy(content = official.content + "Hidden=true\n")))
        assertNull(admit(desktop = official.copy(content = official.content + "MimeType=x-scheme-handler/karing;\n")))
        assertNull(admit(proof = false))
    }

    @Test
    fun `fallback rechecks xdg choice and package proof on every admission`() {
        var handler = ""
        var proof = true
        val calls = mutableListOf<String>()
        fun admit() = KaringLinuxAssociation.admittedCandidate(
            connect = false,
            expected = route,
            handler = {
                calls += "xdg"
                handler
            },
            desktop = {
                calls += "desktop"
                official
            },
            verify = {
                calls += "package"
                proof
            },
        )
        assertNotNull(admit())
        assertEquals(listOf("xdg", "desktop", "package"), calls)
        calls.clear()
        handler = "other.desktop"
        assertNull(admit())
        assertEquals(listOf("xdg"), calls)
        calls.clear()
        handler = ""
        proof = false
        assertNull(admit())
        assertEquals(listOf("xdg", "desktop", "package"), calls)
    }

    @Test
    fun `official 3212 entry without mime requires intact package and empty handler`() {
        val executable = Path.of("/opt/karing/karing")
        var handler = ""
        var packageOwner = "karing: $executable"
        var packageVerified = true
        var secure = true
        val queries = mutableListOf<String>()
        fun admit() = KaringLinuxAssociation.admittedCandidate(
            connect = false,
            expected = route,
            handler = { handler },
            desktop = { official },
            verify = {
                KaringLinuxExecutable.verifiedKaringDeb(
                    executable,
                    regularFile = { true },
                    query = { command ->
                        when {
                            "-W" in command -> {
                                queries += "status"
                                "install ok installed\n1.2.29+3212\namd64\n"
                            }
                            "-S" in command -> {
                                queries += "owner"
                                packageOwner
                            }
                            else -> {
                                queries += "verify"
                                if (packageVerified) "" else "changed"
                            }
                        }
                    },
                    secureFile = { secure },
                    legacyNobody = { false },
                )
            },
        )
        assertNotNull(admit())
        assertEquals(listOf("status", "owner", "verify"), queries)
        queries.clear()
        handler = "other.desktop"
        assertNull(admit())
        assertTrue(queries.isEmpty())
        handler = ""
        packageOwner = "another-package: $executable"
        assertNull(admit())
        packageOwner = "karing: $executable"
        secure = false
        assertNull(admit())
        secure = true
        packageVerified = false
        assertNull(admit())
    }

    @Test
    fun `explicit association or removal disables unassociated fallback`() {
        val key = "x-scheme-handler/karing"
        for (section in listOf("Default Applications", "Added Associations", "Removed Associations")) {
            assertFalse(KaringLinuxAssociation.noSchemeChoice("[$section]\n$key=karing.desktop;\n"))
            assertFalse(KaringLinuxAssociation.noSchemeChoice("[$section]\n$key=\n"))
        }
        assertTrue(KaringLinuxAssociation.noSchemeChoice("[Default Applications]\ntext/plain=editor.desktop;\n"))
        assertFalse(KaringLinuxAssociation.noSchemeChoice("[Removed Associations\n$key=karing.desktop;\n"))
        assertFalse(KaringLinuxAssociation.noSchemeChoice("[Removed Associations]\n$key=\u0000"))
        assertTrue(KaringLinuxAssociation.claimsScheme("[Desktop Entry]\nMimeType=$key;text/plain;\n"))
        assertFalse(KaringLinuxAssociation.claimsScheme("[Desktop Entry]\nMimeType=text/plain;\n"))
    }
}
