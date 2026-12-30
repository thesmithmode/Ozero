package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopAuthBootstrapperTest.FakeNative
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopAuthBootstrapperTest.MemoryVault

class UrnetworkBootstrapperRegistrationRecoveryTest {
    @TempDir
    lateinit var storage: Path
    private val vault = MemoryVault()

    @Test
    fun `failed existing identity login cannot create guest`() {
        val first = FakeNative(loginError = "connection timeout")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        }
        val second = FakeNative(loginError = "400 Bad Request")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(second.api, storage, "1.0", vault = vault).bootstrap()
        }
        assertTrue(second.createArgs.isEmpty())
    }

    @Test
    fun `restart authenticates the same client without persisting session tokens`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        val persisted = JSONObject(String(vault.load()!!, Charsets.UTF_8))
        assertEquals("d34db33f-0000-4000-8000-000000000001", persisted.getString("clientId"))
        assertFalse(persisted.has("clientJwt"))
        assertFalse(persisted.has("byJwt"))
        val second = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("restart"), "1.0", vault = vault).bootstrap()
        assertEquals(persisted.getString("clientId"), second.clientArgs.single().getString("client_id"))
        assertTrue(second.createArgs.isEmpty())
    }

    @Test
    fun `failed wallet login never creates an unrecoverable guest account`() {
        val native = FakeNative(loginError = "400 Bad Request")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }
        assertTrue(native.createArgs.isEmpty())
    }

    @Test
    fun `unknown client registration retries the identical durable operation`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""", registrationError = "timeout")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        }
        val saved = JSONObject(String(vault.load()!!, Charsets.UTF_8))
        assertFalse(saved.has("byJwt"))
        assertFalse(saved.has("clientJwt"))
        val second = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("restart"), "1.0", vault = vault).bootstrap()
        assertTrue(first.registrationArgs.single().similar(second.registrationArgs.single()))
        assertTrue(second.clientArgs.isEmpty())
    }

    @Test
    fun `ambiguous wallet creation is recovered by login without another signup`() {
        val first = FakeNative(loginResult = """{"wallet_auth":{}}""", createError = "timeout")
        first.challengeResponse = { number -> """{"message_template":"challenge-$number"}""" }
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        }
        assertEquals(1, first.createArgs.size)
        val second = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("restart"), "1.0", vault = vault).bootstrap()
        assertTrue(second.createArgs.isEmpty())
    }

    @Test
    fun `temporary login failure before signup allows a later first signup`() {
        val first = FakeNative(loginError = "timeout")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        }
        val second = FakeNative(loginResult = """{"wallet_auth":{}}""")
        second.challengeResponse = { number -> """{"message_template":"challenge-$number"}""" }
        UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("restart"), "1.0", vault = vault).bootstrap()
        assertEquals(1, second.createArgs.size)
    }

    @Test
    fun `revoked client never triggers a new registration`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        val second =
            FakeNative(
                loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""",
                clientResult = """{"error":{"message":"revoked"}}""",
            )
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("restart"), "1.0", vault = vault).bootstrap()
        }
        assertTrue(second.registrationArgs.isEmpty())
        assertEquals(1, second.clientArgs.size)
    }

    @Test
    fun `pending registration never moves to a different endpoint`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""", registrationError = "timeout")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        }
        val second =
            FakeNative(
                loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""",
                registrationEndpoint = "https://other.invalid/network/register-client-v1",
            )
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("restart"), "1.0", vault = vault).bootstrap()
        }
        assertTrue(second.registrationArgs.isEmpty())
    }

    @Test
    fun `conflicting registration response is retained and cannot be retried`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""", registrationError = "terminal")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        }
        val saved = JSONObject(String(vault.load()!!, Charsets.UTF_8))
        assertTrue(saved.getJSONObject("pendingRegistration").getBoolean("blocked"))
        val second = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("restart"), "1.0", vault = vault).bootstrap()
        }
        assertTrue(second.registrationArgs.isEmpty())
        assertTrue(second.createArgs.isEmpty())
    }

    @Test
    fun `ambiguous wallet creation with unbound login does not repeat signup`() {
        val first = FakeNative(loginResult = """{"wallet_auth":{}}""", createError = "timeout")
        first.challengeResponse = { number -> """{"message_template":"challenge-$number"}""" }
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        }
        val second = FakeNative(loginResult = """{"wallet_auth":{}}""")
        assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("restart"), "1.0", vault = vault).bootstrap()
        }
        assertEquals(1, first.createArgs.size)
        assertTrue(second.createArgs.isEmpty())
        assertEquals(1, second.loginArgs.size)
    }

    @Test
    fun `failed saving client identity retains request for exact retry`() {
        var saved: ByteArray? = null
        var failClientSave = true
        val failingVault = object : UrnetworkCredentialVault {
            override fun load() = saved?.clone()
            override fun save(value: ByteArray) {
                if (failClientSave && JSONObject(String(value, Charsets.UTF_8)).has("clientId")) {
                    failClientSave = false
                    throw UrnetworkVaultUnavailable()
                }
                saved = value.clone()
            }

            override fun clear() {
                saved = null
            }
        }
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        assertThrows(UrnetworkVaultUnavailable::class.java) {
            UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = failingVault).bootstrap()
        }
        assertTrue(JSONObject(String(saved!!, Charsets.UTF_8)).has("pendingRegistration"))
        val second = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("retry"), "1.0", vault = failingVault).bootstrap()
        assertTrue(first.registrationArgs.single().similar(second.registrationArgs.single()))
        assertTrue(second.createArgs.isEmpty())
        assertTrue(JSONObject(String(saved!!, Charsets.UTF_8)).has("clientId"))
    }
}
