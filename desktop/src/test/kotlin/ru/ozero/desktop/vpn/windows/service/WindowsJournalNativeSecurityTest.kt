package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.platform.win32.Advapi32Util
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.UserPrincipal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.windows.FakeWindowsLibrary

class WindowsJournalNativeSecurityTest {
    @Test
    fun `missing ProgramData prevents service and recovery paths from using a fallback`(@TempDir root: Path) {
        val absent = NativeWindowsNetworkServiceJournalSecurity(environment = { null })
        assertThrows(IllegalStateException::class.java) { absent.programDataDirectory() }
        assertThrows(IllegalStateException::class.java) { absent.serviceDirectory() }
        val present = NativeWindowsNetworkServiceJournalSecurity(environment = {
            assertEquals("ProgramData", it)
            root.toString()
        })
        assertEquals(root, present.programDataDirectory())
        assertEquals(root.resolve("Ozero/NetworkService"), present.serviceDirectory())
    }

    @Test
    fun `mismatched and incomplete account records never reach principal lookup`() {
        val names = mutableListOf<String>()
        val account = Advapi32Util.Account()
        val security = NativeWindowsNetworkServiceJournalSecurity(
            accountBySid = { account },
            principalByName = { name ->
                names += name
                UserPrincipal { name }
            },
        )
        account.sidString = "S-1-5-11"
        account.fqn = "unexpected"
        assertThrows(IllegalArgumentException::class.java) { security.systemPrincipal() }
        account.sidString = LOCAL_SYSTEM_SID
        account.fqn = null
        assertThrows(IllegalStateException::class.java) { security.systemPrincipal() }
        account.fqn = "system"
        assertEquals("system", security.systemPrincipal().name)
        account.sidString = LOCAL_ADMINISTRATORS_SID.lowercase()
        account.fqn = "administrators"
        assertEquals("administrators", security.administratorsPrincipal().name)
        assertEquals(listOf("system", "administrators"), names)
    }

    @Test
    fun `inaccessible and reparse attributes fail before the ACL check`(@TempDir root: Path) {
        val kernel = FakeWindowsLibrary()
        val security = NativeWindowsNetworkServiceJournalSecurity(kernel = { kernel }, aclView = { null })
        for (attributes in listOf(-1, 0x410, 0x10)) {
            kernel.onInt = { name, args ->
                assertEquals("GetFileAttributesW", name)
                assertEquals(root.toString(), args.single().toString())
                attributes
            }
            if (attributes == 0x10) {
                security.verifyNotReparsePoint(root)
            } else {
                assertThrows(IllegalArgumentException::class.java) { security.verifyNotReparsePoint(root) }
            }
        }
        assertThrows(IllegalStateException::class.java) { security.aclEntries(root) }
    }

    @Test
    fun `ACL view is read without altering its owner or permissions`(@TempDir root: Path) {
        val entry = AclEntry.newBuilder()
            .setPrincipal(UserPrincipal { "owner" })
            .setType(AclEntryType.ALLOW)
            .setPermissions(AclEntryPermission.READ_DATA)
            .build()
        val view = object : AclFileAttributeView {
            override fun name() = "acl"
            override fun getAcl() = mutableListOf(entry)
            override fun setAcl(acl: MutableList<AclEntry>) = error("Unexpected ACL change")
            override fun getOwner() = entry.principal()
            override fun setOwner(owner: UserPrincipal) = error("Unexpected owner change")
        }
        val security = NativeWindowsNetworkServiceJournalSecurity(aclView = {
            assertEquals(root, it)
            view
        })
        assertEquals(listOf(entry), security.aclEntries(root))
    }
}
