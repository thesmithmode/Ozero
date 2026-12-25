package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopFptnTokenStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun storesValidatedTokenAtomicallyWithPrivatePermissionsAndRedactedDisplay() {
        val path = directory.resolve("fptn-token.json")
        val store = DesktopFptnTokenStore(path)
        val rawToken = token("user-secret", "password-secret")

        val saved = store.save(rawToken)
        val loaded = store.load()

        assertEquals(loaded, saved)
        assertEquals(rawToken, saved.rawToken)
        assertEquals(rawToken, loaded?.rawToken)
        assertEquals("user-secret", loaded?.token?.username)
        assertEquals("198.51.100.7", loaded?.token?.servers?.single()?.host)
        assertFalse(saved.toString().contains("password-secret"))
        assertFalse(loaded.toString().contains("password-secret"))
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(path),
            )
        }
    }

    @Test
    fun missingTokenLoadsAsEmptyAndClearRemovesIt() {
        val path = directory.resolve("fptn-token.json")
        val store = DesktopFptnTokenStore(path)

        assertNull(store.load())
        store.save(token())
        store.clear()
        assertNull(store.load())
    }

    @Test
    fun rejectsInvalidOversizedAndNonRegularTokenFilesWithoutExposingSecrets() {
        val path = directory.resolve("fptn-token.json")
        val store = DesktopFptnTokenStore(path)

        val invalid = assertThrows(IOException::class.java) { store.save("fptn:invalid") }
        assertFalse(invalid.message.orEmpty().contains("fptn:invalid"))
        val oversized = "fptn:" + "x".repeat(2 * 1024 * 1024)
        assertThrows(IOException::class.java) { store.save(oversized) }

        Files.writeString(path, "not-json")
        assertThrows(IOException::class.java) { store.load() }

        Files.delete(path)
        val target = directory.resolve("target.json")
        Files.writeString(target, JSONObject().put("version", 1).put("token", token()).toString())
        val nonRegular = directory.resolve("non-regular")
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            Files.createSymbolicLink(nonRegular, target.fileName)
        } else {
            Files.createDirectory(nonRegular)
        }
        assertThrows(IOException::class.java) { DesktopFptnTokenStore(nonRegular).load() }
    }

    private fun token(username: String = "user", password: String = "pass"): String {
        val json = JSONObject()
            .put("username", username)
            .put("password", password)
            .put(
                "servers",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("name", "Test server")
                        .put("host", "198.51.100.7")
                        .put("port", 443),
                )
            )
            .toString()
        return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
    }
}
