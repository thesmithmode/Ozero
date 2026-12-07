package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport

class DesktopMasqueProfileStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun storesProfileWithPrivatePermissionsAndRoundTripsTransport() {
        val path = directory.resolve("masque.json")
        val store = DesktopMasqueProfileStore(path)
        val profile = MasqueProfile.parse(MASQUE_PROFILE_JSON)

        store.save(DesktopMasqueSettings(profile, MasqueTransport.H2))

        val loaded = store.load()
        assertEquals(profile.exportJson(), loaded.profile?.exportJson())
        assertEquals(MasqueTransport.H2, loaded.transport)
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(path),
            )
        }
        assertFalse(loaded.toString().contains("masque-secret-token"))
    }

    @Test
    fun desktopEngineConfigEnablesIPv6ForTheValidatedDualStackProfile() {
        val profile = MasqueProfile.parse(MASQUE_PROFILE_JSON)

        val config = org.json.JSONObject(DesktopMasqueSettings(profile, MasqueTransport.H2).engineConfigJson())

        assertEquals(profile.exportJson(), config.getString("profileJson"))
        assertEquals("H2", config.getString("transport"))
        assertEquals(true, config.getBoolean("ipv6Enabled"))
    }

    @Test
    fun rejectsMalformedOrNonRegularProfileFiles() {
        val path = directory.resolve("masque.json")
        Files.writeString(path, "not-json")

        assertThrows(java.io.IOException::class.java) { DesktopMasqueProfileStore(path).load() }
    }

    private companion object {
        const val MASQUE_PROFILE_JSON =
            """{"private_key":"private","endpoint_pub_key":"public","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"account-id","access_token":"masque-secret-token"}"""
    }
}
