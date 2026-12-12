package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule

class DesktopRoutingPolicyStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun missingFileUsesEngineDefaultWithNoRules() {
        val store = DesktopRoutingPolicyStore(directory.resolve("missing/routing.json"))

        assertEquals(
            DesktopRoutingPolicy(
                defaultAction = DesktopRoutingAction.ENGINE,
                rules = emptyList(),
                defaultEngineId = null,
            ),
            store.load(),
        )
    }

    @Test
    fun savesAndLoadsPolicyWithOwnerOnlyFileAndDirectoryPermissions() {
        val file = directory.resolve("private/routing.json")
        val policy = policy()
        val store = DesktopRoutingPolicyStore(file)

        store.save(policy)

        assertEquals(policy, store.load())
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file),
            )
            assertEquals(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
                Files.getPosixFilePermissions(file.parent),
            )
        } else {
            val owner = Files.getOwner(file)
            assertTrue(
                Files.getFileAttributeView(file, java.nio.file.attribute.AclFileAttributeView::class.java)
                    .acl.all { it.principal() == owner && it.permissions().containsAll(ALL_ACL_PERMISSIONS) }
            )
        }
    }

    @Test
    fun exportAndImportRoundTripAndImportUpdatesTheLiveStore() {
        val live = directory.resolve("live/routing.json")
        val exported = directory.resolve("exported.json")
        val source = DesktopRoutingPolicyStore(live)
        val target = DesktopRoutingPolicyStore(directory.resolve("target/routing.json"))
        source.save(policy())

        source.exportPolicy(exported)
        val imported = target.importPolicy(exported)

        assertEquals(policy(), imported)
        assertEquals(policy(), target.load())
    }

    @Test
    fun importRejectsInvalidOrOversizedJsonWithoutChangingLivePolicy() {
        val live = directory.resolve("live/routing.json")
        val store = DesktopRoutingPolicyStore(live)
        val original = policy()
        store.save(original)
        val malformed = directory.resolve("malformed.json")
        val oversized = directory.resolve("oversized.json")
        Files.writeString(malformed, "{\"version\":1}")
        Files.write(oversized, ByteArray(DesktopRoutingPolicyJson.MAX_JSON_BYTES + 1))

        assertThrows(IOException::class.java) { store.importPolicy(malformed) }
        assertThrows(IOException::class.java) { store.importPolicy(oversized) }
        assertEquals(original, store.load())
    }

    @Test
    fun loadRejectsInvalidUtf8AndOversizedStoreFiles() {
        val file = directory.resolve("routing.json")
        val store = DesktopRoutingPolicyStore(file)
        Files.write(file, byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(IOException::class.java) { store.load() }

        Files.write(file, ByteArray(DesktopRoutingPolicyJson.MAX_JSON_BYTES + 1))
        assertThrows(IOException::class.java) { store.load() }
    }

    @Test
    fun rejectsSymlinkedLiveFileAndSymlinkedImportSource() {
        val target = directory.resolve("target.json")
        Files.writeString(target, DesktopRoutingPolicyJson.toJson(policy()))
        val liveLink = directory.resolve("live-link.json")
        val sourceLink = directory.resolve("source-link.json")
        createSymlinkOrSkip(liveLink, target)
        createSymlinkOrSkip(sourceLink, target)

        assertThrows(IOException::class.java) { DesktopRoutingPolicyStore(liveLink).load() }
        assertThrows(IOException::class.java) {
            DesktopRoutingPolicyStore(directory.resolve("other.json")).importPolicy(sourceLink)
        }
        assertThrows(IOException::class.java) { DesktopRoutingPolicyStore(liveLink).save(policy()) }
    }

    @Test
    fun rejectsSymlinkedParentAndExportDestination() {
        val realDirectory = Files.createDirectory(directory.resolve("real"))
        val parentLink = directory.resolve("parent-link")
        createSymlinkOrSkip(parentLink, realDirectory)
        val store = DesktopRoutingPolicyStore(parentLink.resolve("routing.json"))

        assertThrows(IOException::class.java) { store.load() }
        assertThrows(IOException::class.java) { store.save(policy()) }

        val exportedTarget = directory.resolve("export-target.json")
        Files.writeString(exportedTarget, "existing")
        val exportedLink = directory.resolve("export-link.json")
        createSymlinkOrSkip(exportedLink, exportedTarget)
        assertThrows(IOException::class.java) {
            DesktopRoutingPolicyStore(directory.resolve("store.json")).exportPolicy(exportedLink, policy())
        }
        assertEquals("existing", Files.readString(exportedTarget))
    }

    @Test
    fun exportCannotOverwriteTheLivePolicyFile() {
        val file = directory.resolve("routing.json")
        val store = DesktopRoutingPolicyStore(file)
        store.save(policy())

        assertThrows(IOException::class.java) { store.exportPolicy(file, policy()) }
    }

    @Test
    fun `nested live policy survives invalid source and destination paths`() {
        val file = directory.resolve("config/private/routing.json")
        val store = DesktopRoutingPolicyStore(file)
        val missing = directory.resolve("absent/routing.json")
        val directoryTarget = Files.createDirectory(directory.resolve("target"))
        val marker = Files.writeString(directoryTarget.resolve("marker"), "original")
        store.save(policy())
        val original = Files.readString(file)
        listOf(
            missing to "Routing policy path is not available",
            marker.resolve("child") to "Routing policy parent path is not a directory",
            directoryTarget to "Routing policy path is not a regular file",
        ).forEach { (source, reason) ->
            val failure = assertThrows(IOException::class.java) { store.importPolicy(source) }
            assertEquals(reason, failure.message)
            assertEquals(original, Files.readString(file))
        }
        val unavailable = assertThrows(IOException::class.java) { store.exportPolicy(missing) }
        assertEquals("Routing policy export directory is not available", unavailable.message)
        assertTrue(Files.notExists(missing.parent))
        val invalid = assertThrows(IOException::class.java) { store.exportPolicy(directoryTarget) }
        assertEquals("Routing policy path is not a regular file", invalid.message)
        assertEquals("original", Files.readString(marker))
        assertEquals(policy(), store.load())
    }

    private fun createSymlinkOrSkip(link: Path, target: Path) {
        try {
            Files.createSymbolicLink(link, target)
        } catch (_: Exception) {
            assumeTrue(false, "Symbolic links are unavailable on this test host")
        }
    }

    private fun policy() = DesktopRoutingPolicy(
        defaultAction = DesktopRoutingAction.ENGINE,
        rules = listOf(
            DesktopRoutingRule(
                id = "browser",
                priority = 17,
                enabled = true,
                processNames = listOf("browser.exe"),
                domains = listOf("example.org"),
                action = DesktopRoutingAction.DIRECT,
            ),
        ),
    )

    companion object {
        private val ALL_ACL_PERMISSIONS = java.util.EnumSet.allOf(AclEntryPermission::class.java)
    }
}
