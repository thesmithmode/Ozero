package ru.ozero.desktop.vpn.windows.service

import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.UserPrincipal
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Test

class WindowsNetworkServiceJournalAclMatrixTest {
    @Test
    fun `journal ACL permits writes only to system and administrators`() {
        val system = Principal("SYSTEM")
        val administrators = Principal("Administrators")
        val ordinaryUser = Principal("Interactive user")

        assertDoesNotThrow {
            validateWindowsJournalWriteAcl(
                listOf(allow(system, AclEntryPermission.WRITE_DATA)),
                system,
                administrators,
            )
        }
        assertDoesNotThrow {
            validateWindowsJournalWriteAcl(
                listOf(allow(administrators, AclEntryPermission.DELETE)),
                system,
                administrators,
            )
        }
        assertDoesNotThrow {
            validateWindowsJournalWriteAcl(
                listOf(allow(ordinaryUser, AclEntryPermission.READ_DATA)),
                system,
                administrators,
            )
        }
        assertDoesNotThrow {
            validateWindowsJournalWriteAcl(emptyList(), system, administrators)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateWindowsJournalWriteAcl(
                listOf(allow(ordinaryUser, AclEntryPermission.APPEND_DATA)),
                system,
                administrators,
            )
        }
    }

    @Test
    fun `every write capable ACL permission is restricted to system and administrators`() {
        val system = Principal("SYSTEM")
        val administrators = Principal("Administrators")
        val ordinaryUser = Principal("Interactive user")
        val writePermissions = listOf(
            AclEntryPermission.WRITE_DATA,
            AclEntryPermission.APPEND_DATA,
            AclEntryPermission.WRITE_ATTRIBUTES,
            AclEntryPermission.WRITE_ACL,
            AclEntryPermission.WRITE_OWNER,
            AclEntryPermission.DELETE,
            AclEntryPermission.DELETE_CHILD,
        )

        writePermissions.forEach { permission ->
            assertDoesNotThrow {
                validateWindowsJournalWriteAcl(listOf(allow(system, permission)), system, administrators)
            }
            assertDoesNotThrow {
                validateWindowsJournalWriteAcl(
                    listOf(allow(administrators, permission)),
                    system,
                    administrators,
                )
            }
            assertThrows(IllegalArgumentException::class.java) {
                validateWindowsJournalWriteAcl(listOf(allow(ordinaryUser, permission)), system, administrators)
            }
        }

        val readOnlyPermissions = listOf(
            AclEntryPermission.READ_DATA,
            AclEntryPermission.READ_NAMED_ATTRS,
            AclEntryPermission.READ_ATTRIBUTES,
            AclEntryPermission.READ_ACL,
            AclEntryPermission.EXECUTE,
            AclEntryPermission.SYNCHRONIZE,
        )
        assertDoesNotThrow {
            validateWindowsJournalWriteAcl(
                listOf(allow(ordinaryUser, *readOnlyPermissions.toTypedArray())),
                system,
                administrators,
            )
        }
    }

    private fun allow(principal: UserPrincipal, permission: AclEntryPermission): AclEntry =
        allow(principal, *arrayOf(permission))

    private fun allow(principal: UserPrincipal, vararg permissions: AclEntryPermission): AclEntry =
        AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(principal)
            .setPermissions(*permissions)
            .build()

    private data class Principal(private val value: String) : UserPrincipal {
        override fun getName(): String = value
    }
}
