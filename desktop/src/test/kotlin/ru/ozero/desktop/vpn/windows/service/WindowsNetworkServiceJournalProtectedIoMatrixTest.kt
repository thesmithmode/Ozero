package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.UserPrincipal
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsNetworkServiceJournalProtectedIoMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `missing service directories still require checking the existing ProgramData ancestor`() {
        val security = FakeSecurity(temp).apply { reparsePath = temp }
        val directory = temp.resolve("Ozero/NetworkService")
        val journal = WindowsNetworkServiceJournal(directory, security)

        assertThrows(IllegalArgumentException::class.java) { journal.beginHealthRpcTrace() }
        assertEquals(listOf(temp), security.checkedReparsePaths)
        assertFalse(Files.exists(directory.parent))
    }

    @Test
    fun `native path attribute interpretation rejects inaccessible and reparse paths`() {
        assertDoesNotThrow { requireWindowsJournalPathAttributes(0x10) }
        assertThrows(IllegalArgumentException::class.java) {
            requireWindowsJournalPathAttributes(WINDOWS_INVALID_FILE_ATTRIBUTES)
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireWindowsJournalPathAttributes(WINDOWS_FILE_ATTRIBUTE_REPARSE_POINT)
        }
    }

    @Test
    fun `trace and startup writes reject existing unsafe targets before truncation`() {
        val trace = fixture()
        val traceFile = trace.directory.resolve("health-rpc.trace")
        Files.writeString(traceFile, "original trace")
        trace.security.reparsePath = traceFile
        assertThrows(IllegalArgumentException::class.java) { trace.journal.beginHealthRpcTrace() }
        assertEquals("original trace", Files.readString(traceFile))

        val startup = fixture(directory = temp.resolve("Ozero/Startup"))
        val startupFile = startup.directory.resolve("startup-stage.txt")
        Files.writeString(startupFile, "original stage")
        startup.security.reparsePath = startupFile
        assertThrows(IllegalArgumentException::class.java) { startup.journal.recordStartupStage("SERVICE_STARTING") }
        assertEquals("original stage", Files.readString(startupFile))
    }

    @Test
    fun `diagnostic rotation rejects unsafe source and destination before moving files`() {
        for (unsafeName in listOf("service-diagnostics.log", "service-diagnostics.previous.log")) {
            val fixture = fixture(directory = temp.resolve("Ozero/$unsafeName"))
            val current = fixture.directory.resolve("service-diagnostics.log")
            val previous = fixture.directory.resolve("service-diagnostics.previous.log")
            val contents = "x".repeat(1024 * 1024)
            Files.writeString(current, contents)
            Files.writeString(previous, "previous")
            fixture.security.reparsePath = fixture.directory.resolve(unsafeName)

            assertThrows(IllegalArgumentException::class.java) {
                fixture.journal.recordFailure("STARTUP", IllegalStateException("failed"))
            }
            assertEquals(contents, Files.readString(current))
            assertEquals("previous", Files.readString(previous))
        }
    }

    @Test
    fun `protected write validates paths owner and ACL then atomically publishes with checkpoints`() {
        val fixture = fixture()
        val stages = mutableListOf<WindowsWarpStartupStage>()

        // The trace target starts absent, exercising the protected-parent walk before file creation.
        fixture.journal.beginWarpStartupTrace()
        fixture.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL) { stages += it }

        assertTrue(Files.isRegularFile(fixture.directory.resolve("warp-lease.bin")))
        assertTrue(Files.isRegularFile(fixture.directory.resolve("warp-startup-stage.txt")))
        assertEquals(
            listOf(
                WindowsWarpStartupStage.PENDING_JOURNAL_STARTED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TARGET_VALIDATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_CREATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WRITTEN,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_ASSIGN_STARTED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WITHIN_PROGRAMDATA,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_REPARSE_VALIDATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_ACL_VIEW_AVAILABLE,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_READ,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_VALIDATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WRITE_ACL_VALIDATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_VALIDATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_SIZED,
                WindowsWarpStartupStage.PENDING_JOURNALED,
            ),
            stages,
        )
        assertTrue(fixture.security.checkedReparsePaths.contains(fixture.directory))
        assertTrue(fixture.security.checkedAclPaths.contains(fixture.directory))
    }

    @Test
    fun `escaped directory and reparse paths fail before creating journal or temporary file`() {
        val escaped = fixture(
            directory = temp.resolve("outside"),
            programData = temp.resolve("ProgramData"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            escaped.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL)
        }
        assertNoTemporaryFiles(escaped.directory)

        val reparse = fixture()
        reparse.security.reparsePath = reparse.directory
        assertThrows(IllegalArgumentException::class.java) {
            reparse.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL)
        }
        assertFalse(Files.exists(reparse.directory.resolve("warp-lease.bin")))
        assertNoTemporaryFiles(reparse.directory)
    }

    @Test
    fun `directory owner and ACL rejection occurs before the temporary write`() {
        val wrongOwner = fixture()
        wrongOwner.security.ownerOverrides[wrongOwner.directory] = wrongOwner.security.untrusted
        assertThrows(IllegalArgumentException::class.java) {
            wrongOwner.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL)
        }
        assertNoTemporaryFiles(wrongOwner.directory)

        val unsafeAcl = fixture()
        unsafeAcl.security.aclOverrides[unsafeAcl.directory] = listOf(
            acl(unsafeAcl.security.untrusted, AclEntryPermission.WRITE_DATA),
        )
        assertThrows(IllegalArgumentException::class.java) {
            unsafeAcl.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL)
        }
        assertNoTemporaryFiles(unsafeAcl.directory)

        val changedOwner = fixture()
        changedOwner.security.directoryOwnerMismatchAfterPathValidation = changedOwner.directory
        assertThrows(IllegalArgumentException::class.java) {
            changedOwner.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL)
        }
        assertNoTemporaryFiles(changedOwner.directory)
    }

    @Test
    fun `temporary owner and ACL failures remove fresh temporary file and do not publish target`() {
        val wrongTempOwner = fixture()
        val target = wrongTempOwner.directory.resolve("warp-lease.bin")
        wrongTempOwner.security.temporaryOwnerOverride = wrongTempOwner.security.untrusted
        val ownerStages = mutableListOf<WindowsWarpStartupStage>()
        val ownerFailure = assertThrows(IllegalArgumentException::class.java) {
            wrongTempOwner.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL) { ownerStages += it }
        }
        assertFalse(Files.exists(target))
        assertNoTemporaryFiles(wrongTempOwner.directory)
        assertTrue(
            ownerStages.contains(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_READ),
            "stages=$ownerStages failure=${ownerFailure.message}",
        )
        assertFalse(ownerStages.contains(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_VALIDATED))

        val unsafeTempAcl = fixture()
        val aclTarget = unsafeTempAcl.directory.resolve("warp-lease.bin")
        unsafeTempAcl.security.temporaryAclOverride = listOf(
            acl(unsafeTempAcl.security.untrusted, AclEntryPermission.DELETE),
        )
        val aclStages = mutableListOf<WindowsWarpStartupStage>()
        assertThrows(IllegalArgumentException::class.java) {
            unsafeTempAcl.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL) { aclStages += it }
        }
        assertNoTemporaryFiles(unsafeTempAcl.directory)
        assertFalse(Files.exists(aclTarget))
        assertTrue(aclStages.contains(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_ACL_VIEW_AVAILABLE))
        assertFalse(aclStages.contains(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WRITE_ACL_VALIDATED))
    }

    @Test
    fun `temporary reparse rejection cleans up fresh write`() {
        val fixture = fixture()
        fixture.security.rejectTemporaryReparse = true
        val stages = mutableListOf<WindowsWarpStartupStage>()

        assertThrows(IllegalArgumentException::class.java) {
            fixture.journal.persistWarpPending(UUID.randomUUID(), OWNER_SID, TUNNEL) { stages += it }
        }

        assertFalse(Files.exists(fixture.directory.resolve("warp-lease.bin")))
        assertNoTemporaryFiles(fixture.directory)
        assertTrue(stages.contains(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_CREATED))
        assertFalse(stages.contains(WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_VALIDATED))
    }

    private fun classifier(security: FakeSecurity): WindowsClassifierRuntimeSecurity =
        WindowsClassifierRuntimeSecurity({ null }, security::verifyNotReparsePoint, security) { _, _, _, _ ->
            error("Verifying owner and ACL must not execute a command")
        }

    @Test
    fun `only newly created classifier paths can be handed from Administrators to LocalSystem`() {
        val (directory, security) = fixture()
        val executable = Files.createFile(directory.resolve("sing-box.exe"))
        val protection = classifier(security)
        security.ownerOverrides[directory] = security.administrators
        security.ownerOverrides[executable] = security.administrators
        assertThrows(IllegalArgumentException::class.java) { protection.requireDirectory(directory) }
        assertTrue(security.ownershipChanges.isEmpty())
        protection.protectCreatedDirectory(directory)
        protection.protectCreatedFile(executable)
        assertEquals(listOf(directory, executable), security.ownershipChanges)
        assertEquals(security.system, security.owner(executable))
        protection.requireDirectory(directory)
        assertEquals(listOf(directory, directory, executable, executable, directory), security.checkedAclPaths)
    }

    @Test
    fun `unsafe ownership or ACL prevents taking possession of new classifier code`() {
        val (directory, security) = fixture()
        val executable = Files.createFile(directory.resolve("sing-box.exe"))
        val protection = classifier(security)
        security.ownerOverrides[executable] = security.untrusted
        assertThrows(IllegalArgumentException::class.java) { protection.protectCreatedFile(executable) }
        security.ownerOverrides[executable] = security.administrators
        security.aclOverrides[executable] = listOf(acl(security.untrusted, AclEntryPermission.WRITE_OWNER))
        assertThrows(IllegalArgumentException::class.java) { protection.protectCreatedFile(executable) }
        security.ownerOverrides[executable] = security.system
        assertThrows(IllegalArgumentException::class.java) { protection.protectCreatedFile(executable) }
        assertTrue(security.ownershipChanges.isEmpty())
    }

    @Test
    fun `classifier checks the entry type reparse flags and effective owner after assignment`() {
        val (directory, security) = fixture()
        val protection = classifier(security)
        assertThrows(IllegalArgumentException::class.java) { protection.protectCreatedFile(directory) }
        val library = Files.createFile(directory.resolve("libcronet.dll"))
        security.reparsePath = library
        assertThrows(IllegalArgumentException::class.java) { protection.protectCreatedFile(library) }
        security.reparsePath = null
        security.ownerOverrides[library] = security.administrators
        security.ignoreOwnershipChange = true
        assertThrows(IllegalArgumentException::class.java) { protection.protectCreatedFile(library) }
        assertEquals(listOf(library), security.ownershipChanges)
        security.ownerOverrides[library] = security.system
        protection.protectCreatedFile(library)
        assertEquals(listOf(library), security.ownershipChanges)
    }

    @Test
    fun `classifier grants read and execute only with the requested inheritance and a valid SID`() {
        val (directory, security) = fixture()
        val grants = mutableListOf<List<String>>()
        val protection = WindowsClassifierRuntimeSecurity({ temp.toString() }, {}, security) { exe, path, _, args ->
            assertEquals(temp.resolve("System32/icacls.exe"), exe)
            assertEquals(directory, path)
            grants += args.toList()
        }
        assertThrows(IllegalArgumentException::class.java) { protection.grantRead(directory, "bad", false) }
        assertThrows(IOException::class.java) { classifier(security).grantRead(directory, OWNER_SID, false) }
        protection.grantRead(directory, "S-1-5-11", false)
        protection.grantRead(directory, OWNER_SID, true)
        assertEquals(
            listOf(listOf("/grant:r", "*S-1-5-11:RX"), listOf("/grant:r", "*$OWNER_SID:(OI)(CI)RX")),
            grants,
        )
    }

    private fun fixture(
        directory: Path = temp.resolve("Ozero/NetworkService"),
        programData: Path = temp,
    ): Fixture {
        Files.createDirectories(directory)
        val security = FakeSecurity(programData)
        return Fixture(directory, security, WindowsNetworkServiceJournal(directory, security))
    }

    private fun assertNoTemporaryFiles(directory: Path) {
        Files.list(directory).use { paths ->
            assertTrue(paths.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }
    }

    private data class Fixture(
        val directory: Path,
        val security: FakeSecurity,
        val journal: WindowsNetworkServiceJournal,
    )

    private class FakeSecurity(private val programData: Path) : WindowsNetworkServiceJournalSecurity {
        val system = Principal("system")
        val administrators = Principal("administrators")
        val untrusted = Principal("untrusted")
        val checkedReparsePaths = mutableListOf<Path>()
        val checkedAclPaths = mutableListOf<Path>()
        val ownershipChanges = mutableListOf<Path>()
        var ignoreOwnershipChange = false
        val ownerOverrides = mutableMapOf<Path, UserPrincipal>()
        val ownerReadCounts = mutableMapOf<Path, Int>()
        val aclOverrides = mutableMapOf<Path, List<AclEntry>>()
        var temporaryOwnerOverride: UserPrincipal? = null
        var temporaryAclOverride: List<AclEntry>? = null
        var reparsePath: Path? = null
        var rejectTemporaryReparse = false
        var directoryOwnerMismatchAfterPathValidation: Path? = null

        override fun programDataDirectory(): Path = programData

        override fun verifyNotReparsePoint(path: Path) {
            checkedReparsePaths.add(path)
            require(path != reparsePath) { "simulated reparse point" }
            require(!(rejectTemporaryReparse && path.fileName.toString().endsWith(".tmp"))) {
                "simulated temporary reparse point"
            }
        }

        override fun owner(path: Path): UserPrincipal {
            if (path.fileName.toString().endsWith(".tmp")) {
                return temporaryOwnerOverride ?: system
            }
            if (path == directoryOwnerMismatchAfterPathValidation) {
                val readCount = (ownerReadCounts[path] ?: 0) + 1
                ownerReadCounts[path] = readCount
                return if (readCount == 1) system else untrusted
            }
            return ownerOverrides[path] ?: system
        }

        override fun aclEntries(path: Path): List<AclEntry> {
            checkedAclPaths.add(path)
            if (path.fileName.toString().endsWith(".tmp")) {
                return temporaryAclOverride ?: listOf(acl(system, AclEntryPermission.WRITE_DATA))
            }
            return aclOverrides[path] ?: listOf(acl(system, AclEntryPermission.WRITE_DATA))
        }

        override fun systemPrincipal(): UserPrincipal = system
        override fun administratorsPrincipal(): UserPrincipal = administrators

        override fun setOwner(path: Path, owner: UserPrincipal) {
            ownershipChanges.add(path)
            if (!ignoreOwnershipChange) ownerOverrides[path] = owner
        }
    }

    private data class Principal(private val value: String) : UserPrincipal {
        override fun getName(): String = value
    }

    private companion object {
        const val OWNER_SID = "S-1-5-21-1-2-3-1001"
        const val TUNNEL = "ozero123456789"

        fun acl(principal: UserPrincipal, permission: AclEntryPermission): AclEntry =
            AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(principal)
                .setPermissions(permission)
                .build()
    }
}
