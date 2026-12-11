package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopCredentialConfigPersistenceMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `MasterDNS store defaults when absent and rejects malformed unsupported oversized and invalid data`() {
        val path = temp.resolve("masterdns.json")
        val store = DesktopMasterDnsConfigStore(path)
        assertEquals(DesktopMasterDnsConfig(), store.load())

        val invalidDocuments = listOf(
            "{",
            "[]",
            "{}",
            JSONObject().put("version", 2).put("configToml", "").put("resolvers", JSONArray()).toString(),
            JSONObject().put("version", 1).put("configToml", "").put("resolvers", JSONArray())
                .put("extra", "field").toString(),
            JSONObject().put("version", 1).put("configToml", 4).put("resolvers", JSONArray()).toString(),
            JSONObject().put("version", 1).put("configToml", "").put("resolvers", JSONArray().put(7)).toString(),
            JSONObject().put("version", 1).put("configToml", "")
                .put("resolvers", JSONArray().put("https://dns.example")).toString(),
            JSONObject().put("version", 1).put("configToml", "").put("resolvers", JSONArray().put("x".repeat(254)))
                .toString(),
            JSONObject().put("version", 1).put("configToml", "")
                .put("resolvers", JSONArray((0..128).map { "dns$it.example" })).toString(),
            JSONObject().put("version", 1).put("configToml", "x".repeat(128 * 1024 + 1))
                .put("resolvers", JSONArray()).toString(),
        )
        invalidDocuments.forEach { contents ->
            Files.writeString(path, contents)
            assertThrows(IOException::class.java) { store.load() }
        }

        Files.write(path, ByteArray(140_001))
        assertThrows(IOException::class.java) { store.load() }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopMasterDnsConfig(resolvers = List(129) { "dns$it.example" })
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopMasterDnsConfig(configToml = "x".repeat(128 * 1024 + 1))
        }
    }

    @Test
    fun `MasterDNS replacement is atomic private and leaves no temporary files`() {
        val path = temp.resolve("nested/masterdns.json")
        val store = DesktopMasterDnsConfigStore(path)
        val first = DesktopMasterDnsConfig("ENCRYPTION_KEY = \"secret-a\"", listOf("1.1.1.1"))
        val second = DesktopMasterDnsConfig("ENCRYPTION_KEY = \"secret-b\"", listOf("dns.example:443"))

        store.save(first)
        val firstBytes = Files.readAllBytes(path)
        store.save(second)

        assertFalse(firstBytes.contentEquals(Files.readAllBytes(path)))
        assertEquals(second, store.load())
        assertTrue(
            Files.list(path.parent).use { entries ->
                entries.noneMatch { it.fileName.toString().startsWith(".ozero-masterdns-") }
            }
        )
        posixPermissions(path)?.let { permissions ->
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), permissions)
        }
        posixPermissions(path.parent)?.let { permissions ->
            assertEquals(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
                permissions,
            )
        }
    }

    @Test
    fun `MasterDNS refuses symlink and directory paths without changing their targets`() {
        val target = temp.resolve("masterdns-target.json")
        val sentinel = "preserve-this"
        Files.writeString(target, sentinel)
        val link = temp.resolve("masterdns-link.json")
        val linked = runCatching { Files.createSymbolicLink(link, target.fileName) }.isSuccess
        assumeTrue(linked, "Symbolic links are unavailable for this account")

        assertThrows(IOException::class.java) { DesktopMasterDnsConfigStore(link).load() }
        assertThrows(IOException::class.java) {
            DesktopMasterDnsConfigStore(link).save(DesktopMasterDnsConfig(configToml = "replacement"))
        }
        assertEquals(sentinel, Files.readString(target))

        val directory = temp.resolve("masterdns-directory")
        Files.createDirectory(directory)
        assertThrows(IOException::class.java) { DesktopMasterDnsConfigStore(directory).load() }
        assertThrows(IOException::class.java) {
            DesktopMasterDnsConfigStore(directory).save(DesktopMasterDnsConfig())
        }
    }

    @Test
    fun `FPTN store rejects malformed format UTF8 and oversized files without leaking token data`() {
        val path = temp.resolve("fptn-token.json")
        val store = DesktopFptnTokenStore(path)
        val invalidDocuments = listOf(
            "{",
            "[]",
            "{}",
            JSONObject().put("version", 2).put("token", token()).toString(),
            JSONObject().put("version", 1).put("token", 4).toString(),
            JSONObject().put("version", 1).put("token", token()).put("secret", "extra").toString(),
            JSONObject().put("version", 1).put("token", "fptn:bad-secret-value").toString(),
        )
        invalidDocuments.forEach { contents ->
            Files.writeString(path, contents)
            val failure = assertThrows(IOException::class.java) { store.load() }
            assertFalse(failure.message.orEmpty().contains("bad-secret-value"))
        }
        Files.write(path, byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(IOException::class.java) { store.load() }

        val tokenOverLimit = "fptn:" + "x".repeat(2 * 1024 * 1024 - 4)
        Files.writeString(path, JSONObject().put("version", 1).put("token", tokenOverLimit).toString())
        assertThrows(IOException::class.java) { store.load() }

        Files.write(path, ByteArray(2 * 1024 * 1024 + 257))
        assertThrows(IOException::class.java) { store.load() }
    }

    @Test
    fun `FPTN replacement remains private and removes temporary file after commit`() {
        val path = temp.resolve("fptn-token.json")
        val store = DesktopFptnTokenStore(path)
        val first = token("first-user", "first-password")
        val second = token("second-user", "second-password")

        store.save(first)
        val oldData = Files.readAllBytes(path)
        store.save(second)

        assertFalse(oldData.contentEquals(Files.readAllBytes(path)))
        assertEquals(second, store.load()?.rawToken)
        assertTrue(
            Files.list(path.parent).use { entries ->
                entries.noneMatch { it.fileName.toString().startsWith(".ozero-fptn-") }
            }
        )
        assertFalse(Files.readString(path).contains("second-password"))
        posixPermissions(path)?.let { permissions ->
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), permissions)
        }
    }

    @Test
    fun `FPTN refuses symlink and directory paths for load save and clear`() {
        val target = temp.resolve("token-target.json")
        Files.writeString(target, "sentinel")
        val link = temp.resolve("token-link.json")
        val linked = runCatching { Files.createSymbolicLink(link, target.fileName) }.isSuccess
        assumeTrue(linked, "Symbolic links are unavailable for this account")
        val linkStore = DesktopFptnTokenStore(link)

        assertThrows(IOException::class.java) { linkStore.load() }
        assertThrows(IOException::class.java) { linkStore.save(token()) }
        assertThrows(IOException::class.java) { linkStore.clear() }
        assertEquals("sentinel", Files.readString(target))

        val directory = temp.resolve("token-directory")
        Files.createDirectory(directory)
        val directoryStore = DesktopFptnTokenStore(directory)
        assertThrows(IOException::class.java) { directoryStore.load() }
        assertThrows(IOException::class.java) { directoryStore.save(token()) }
        assertThrows(IOException::class.java) { directoryStore.clear() }
        assertTrue(Files.isDirectory(directory))
    }

    private fun token(username: String = "user", password: String = "pass"): String {
        val json = JSONObject()
            .put("username", username)
            .put("password", password)
            .put(
                "servers",
                JSONArray().put(
                    JSONObject().put("name", "Test").put("host", "198.51.100.7").put("port", 443),
                ),
            )
            .toString()
        return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    private fun posixPermissions(path: Path): Set<PosixFilePermission>? =
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) Files.getPosixFilePermissions(path) else null
}
