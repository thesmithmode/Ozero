package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UrnetworkDesktopAuthBootstrapperTest {
    @TempDir
    lateinit var storage: Path
    private val vault = object : UrnetworkCredentialVault {
        var value: ByteArray? = null
        var unavailable = false
        override fun load(): ByteArray? {
            if (unavailable) throw UrnetworkVaultUnavailable()
            return value?.clone()
        }

        override fun save(value: ByteArray) {
            if (unavailable) throw UrnetworkVaultUnavailable()
            this.value = value.clone()
        }

        override fun clear() {
            value = null
        }
    }

    internal class FakeNative(
        val loginError: String? = null,
        val loginResult: String? = null,
        val guestResult: String = """{"network":{"by_jwt":"guest-jwt"}}""",
        val managerHandle: Long = 1L,
        val spaceHandle: Long = 2L,
        val apiHandle: Long = 3L,
        val clientResult: String? =
            """{"by_client_jwt":"client-jwt","client_id":"d34db33f-0000-4000-8000-000000000001"}""",
        val clientError: String? = null,
        val registrationError: String? = null,
        val createError: String? = null,
        val registrationEndpoint: String = "https://example.invalid/network/register-client-v1",
    ) {
        val challenges = mutableListOf<JSONObject>()
        val events = mutableListOf<String>()
        var challengeResult = """{"message_template":"Sign in to URnetwork: test challenge"}"""
        var challengeResponse: (Int) -> String = { challengeResult }
        val loginArgs = mutableListOf<JSONObject>()
        val createArgs = mutableListOf<JSONObject>()
        val byJwts = mutableListOf<String>()
        val clientArgs = mutableListOf<JSONObject>()
        val registrationArgs = mutableListOf<JSONObject>()
        val closedSpaces = mutableListOf<Long>()
        val closedManagers = mutableListOf<Long>()
        val released = mutableListOf<Long>()
        val activeSpaces = mutableListOf<Long>()
        var freeMemoryCalls = 0
        var failSpaceClose = false
        var pinResult: Byte = 1
        val installedPins = mutableListOf<String>()
        var connectionStatus: () -> String? = { "CONNECTED" }

        private fun text(value: String): Pointer = Memory(value.toByteArray().size + 1L).apply { setString(0, value) }

        val api: UrnetworkNativeApi = Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader,
            arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "urnet_connect_view_controller_get_connection_status" -> connectionStatus()?.let(::text)
                "urnet_new_network_space_manager" -> managerHandle
                "urnet_ozero_new_pinned_network_space_manager" -> {
                    events += "pinned-manager"
                    managerHandle
                }
                "urnet_network_space_manager_update_network_space_values" -> spaceHandle
                "urnet_network_space_get_api" -> apiHandle
                "urnet_ozero_set_control_pins" -> {
                    events += "pins"
                    installedPins += args[1] as String
                    pinResult
                }
                "urnet_network_space_manager_set_active_network_space" -> {
                    activeSpaces += args[1] as Long
                    null
                }
                "urnet_network_space_close" -> {
                    if (failSpaceClose) {
                        failSpaceClose = false
                        throw IllegalStateException("close failed")
                    }
                    closedSpaces += args[0] as Long
                    1.toByte()
                }
                "urnet_network_space_manager_close" -> {
                    closedManagers += args[0] as Long
                    1.toByte()
                }
                "urnet_api_auth_wallet_challenge" -> {
                    events += "challenge"
                    challenges += JSONObject(args[1] as String)
                    val result = challengeResponse(challenges.size)
                    (args[2] as UrnetworkNativeApi.AuthCallback).invoke(args[3] as Pointer?, result, null)
                    null
                }
                "urnet_api_auth_login" -> {
                    loginArgs += JSONObject(args[1] as String)
                    (args[2] as UrnetworkNativeApi.AuthCallback).invoke(args[3] as Pointer?, loginResult, loginError)
                    null
                }
                "urnet_api_network_create" -> {
                    val create = JSONObject(args[1] as String)
                    createArgs += create
                    val proof = create.optJSONObject("wallet_auth")
                    val replay = proof != null && loginArgs.any { proof.similar(it.optJSONObject("wallet_auth")) }
                    val result = if (replay) """{"error":{"message":"challenge already used"}}""" else guestResult
                    (args[2] as UrnetworkNativeApi.AuthCallback).invoke(
                        args[3] as Pointer?,
                        if (createError == null) result else null,
                        createError,
                    )
                    null
                }
                "urnet_api_set_by_jwt" -> {
                    byJwts += args[1] as String
                    null
                }
                "urnet_api_auth_network_client" -> {
                    clientArgs += JSONObject(args[1] as String)
                    (args[2] as UrnetworkNativeApi.AuthCallback).invoke(args[3] as Pointer?, clientResult, clientError)
                    null
                }
                "urnet_ozero_registration_endpoint" -> text(registrationEndpoint)
                "urnet_ozero_register_client" -> {
                    registrationArgs += JSONObject(args[1] as String)
                    val error = registrationError ?: clientError
                    if (error != null) {
                        (args[3] as PointerByReference).value =
                            text(if (error == "terminal") "terminal" else "transient")
                        null
                    } else {
                        clientResult?.let(::text)
                    }
                }
                "urnet_new_id" -> text("instance-1")
                "urnet_release" -> {
                    released += args[0] as Long
                    1.toByte()
                }
                "urnet_free_memory" -> {
                    freeMemoryCalls++
                    null
                }
                else -> if (method.returnType == java.lang.Byte.TYPE) 1.toByte() else null
            }
        } as UrnetworkNativeApi
    }

    @Test
    fun `failed pin installation stops before authentication and releases space`() {
        val native = FakeNative().apply { pinResult = 0 }
        val failure = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap("{}")
        }
        assertEquals("URnetwork control-plane pin installation failed", failure.message)
        assertEquals(listOf("{}"), native.installedPins)
        assertTrue(native.challenges.isEmpty())
        assertTrue(native.createArgs.isEmpty())
        assertTrue(native.activeSpaces.isEmpty())
        assertEquals(listOf(2L), native.closedSpaces)
        assertEquals(listOf(1L), native.closedManagers)
    }

    @Test
    fun `failed pin installation retains failed cleanup for retry`() {
        val native = FakeNative().apply {
            pinResult = 0
            failSpaceClose = true
        }
        val failure = assertThrows(UrnetworkStartupCleanupException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap("{}")
        }
        assertTrue(native.challenges.isEmpty())
        assertTrue(native.closedManagers.isEmpty())
        failure.pendingCleanup.close()
        assertEquals(listOf(2L), native.closedSpaces)
        assertEquals(listOf(1L), native.closedManagers)
        assertEquals(1, native.freeMemoryCalls)
    }

    @Test
    fun `JNA pin entry is invoked before the first wallet challenge`() {
        val native = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap("{\"test\":[]}")
        assertEquals(listOf("pinned-manager", "pins", "challenge"), native.events)
        assertEquals(listOf("{\"test\":[]}"), native.installedPins)
    }

    @Test
    fun `failed pinned manager creation stops before space creation and authentication`() {
        val native = FakeNative(managerHandle = 0L)
        val failure = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap("{}")
        }
        assertEquals("URnetwork network-space manager could not be created", failure.message)
        assertEquals(listOf("pinned-manager"), native.events)
        assertTrue(native.installedPins.isEmpty())
        assertTrue(native.challenges.isEmpty())
        assertTrue(native.closedManagers.isEmpty())
    }

    @Test
    fun `wallet sign-in uses the SDK wallet field names`() {
        val native = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")

        UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()

        val wallet = native.loginArgs.single().getJSONObject("wallet_auth")
        assertEquals(
            setOf("wallet_address", "wallet_message", "wallet_signature", "blockchain"),
            wallet.keySet(),
        )
        val challenge = native.challenges.single()
        assertEquals(setOf("wallet_address", "blockchain"), challenge.keySet())
        assertEquals("solana", challenge.getString("blockchain"))
        assertEquals(challenge.getString("wallet_address"), wallet.getString("wallet_address"))
        assertEquals("Sign in to URnetwork: test challenge", wallet.getString("wallet_message"))
        assertEquals("solana", wallet.getString("blockchain"))
        assertEquals(listOf("wallet-jwt"), native.byJwts)
        assertTrue(native.createArgs.isEmpty())
    }

    @Test
    fun `auth transport failure releases native handles without guest registration`() {
        val native = FakeNative(loginError = "connection timeout; private endpoint")
        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }
        assertEquals("AuthTransportException", error.javaClass.simpleName)
        assertEquals("URnetwork auth: action=login category=timeout", error.message)
        assertTrue(native.createArgs.isEmpty())
        assertEquals(listOf(2L), native.closedSpaces)
        assertEquals(listOf(1L), native.closedManagers)
        assertEquals(1, native.freeMemoryCalls)
    }

    @Test
    fun `manager creation failure stops before allocating other native handles`() {
        val native = FakeNative(managerHandle = 0L)

        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }

        assertEquals("URnetwork network-space manager could not be created", error.message)
        assertTrue(native.activeSpaces.isEmpty())
        assertTrue(native.closedManagers.isEmpty())
        assertEquals(0, native.freeMemoryCalls)
    }

    @Test
    fun `space initialization failure closes manager and frees native memory`() {
        val native = FakeNative(spaceHandle = 0L)

        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }

        assertEquals("URnetwork network space could not be initialized", error.message)
        assertEquals(listOf(1L), native.closedManagers)
        assertTrue(native.closedSpaces.isEmpty())
        assertEquals(listOf(1L), native.released)
        assertEquals(1, native.freeMemoryCalls)
    }

    @Test
    fun `missing authentication api deactivates and closes initialized handles`() {
        val native = FakeNative(apiHandle = 0L)

        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }

        assertEquals("URnetwork authentication API is unavailable", error.message)
        assertEquals(listOf(2L, 0L), native.activeSpaces)
        assertEquals(listOf(2L), native.closedSpaces)
        assertEquals(listOf(1L), native.closedManagers)
        assertEquals(1, native.freeMemoryCalls)
    }

    @Test
    fun `client authentication error releases api then rolls back network space`() {
        val native =
            FakeNative(
                loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""",
                clientError = "client token denied",
            )

        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }

        assertEquals("URnetwork auth: action=client category=unavailable", error.message)
        assertEquals(listOf(3L, 2L, 1L), native.released)
        assertEquals(listOf(2L), native.closedSpaces)
        assertEquals(listOf(1L), native.closedManagers)
        assertEquals(listOf(2L, 0L), native.activeSpaces)
        assertEquals(1, native.freeMemoryCalls)
    }

    @Test
    fun `stored identity path must be a regular file and failed bootstrap still cleans native handles`() {
        val native = FakeNative()
        java.nio.file.Files.createDirectory(storage.resolve("device-keypair.bin"))

        val error = assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }

        assertEquals("Stored URnetwork identity is not a regular file", error.message)
        assertTrue(native.loginArgs.isEmpty())
        assertEquals(listOf(3L, 2L, 1L), native.released)
        assertEquals(listOf(2L), native.closedSpaces)
        assertEquals(listOf(1L), native.closedManagers)
    }

    @Test
    fun `stored identity parser rejects truncated and inconsistent key records with cleanup`() {
        val identityPath = storage.resolve("device-keypair.bin")
        val malformedRecords = listOf(
            byteArrayOf(0, 0, 0),
            ByteBuffer.allocate(5).putInt(0).put(1.toByte()).array(),
            ByteBuffer.allocate(6).putInt(1).put(0.toByte()).put(0.toByte()).array(),
        )

        malformedRecords.forEach { bytes ->
            Files.write(identityPath, bytes)
            val native = FakeNative()

            assertThrows(Exception::class.java) {
                UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
            }
            assertEquals(listOf(3L, 2L, 1L), native.released)
            assertEquals(listOf(2L), native.closedSpaces)
            assertEquals(listOf(1L), native.closedManagers)
        }
    }

    @Test
    fun `stored identity over size limit is rejected before wallet authentication`() {
        Files.write(storage.resolve("device-keypair.bin"), ByteArray(8_197))
        val native = FakeNative()

        val error = assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }

        assertEquals("Stored URnetwork identity is too large", error.message)
        assertTrue(native.loginArgs.isEmpty())
        assertEquals(listOf(3L, 2L, 1L), native.released)
    }

    @Test
    fun `bootstrap reuses the saved device identity and deterministic wallet signature`() {
        val firstNative = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(firstNative.api, storage, "1.0", vault = vault).bootstrap()
        val firstWallet = firstNative.loginArgs.single().getJSONObject("wallet_auth")

        vault.save(
            JSONObject(String(vault.load()!!, Charsets.UTF_8))
                .apply {
                    remove("byJwt")
                    remove("clientJwt")
                }.toString()
                .toByteArray(),
        )
        val secondNative = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(secondNative.api, storage.resolve("second"), "1.0", vault = vault).bootstrap()
        val secondWallet = secondNative.loginArgs.single().getJSONObject("wallet_auth")

        assertEquals(firstWallet.getString("wallet_address"), secondWallet.getString("wallet_address"))
        assertEquals(firstWallet.getString("wallet_signature"), secondWallet.getString("wallet_signature"))
        assertTrue(JSONObject(String(vault.load()!!, Charsets.UTF_8)).getString("identity").isNotEmpty())
    }

    @Test
    fun `the device signs each fresh challenge verbatim with its saved Ed25519 identity`() {
        fun login(message: String, directory: Path = storage): JSONObject {
            val native = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
            native.challengeResult = JSONObject().put("message_template", message).toString()
            UrnetworkDesktopAuthBootstrapper(native.api, directory, "1.0", vault = vault).bootstrap()
            return native.loginArgs.single().getJSONObject("wallet_auth")
        }

        val first = login("  URnetwork\nChallenge one — 1  ")
        vault.save(
            JSONObject(String(vault.load()!!, Charsets.UTF_8))
                .apply {
                    remove("byJwt")
                    remove("clientJwt")
                }.toString()
                .toByteArray(),
        )
        val second = login("URnetwork\nChallenge two", storage.resolve("second"))
        assertEquals(first.getString("wallet_address"), second.getString("wallet_address"))
        assertNotEquals(first.getString("wallet_signature"), second.getString("wallet_signature"))
        val encoded =
            ByteBuffer.wrap(
                Base64.getDecoder().decode(JSONObject(String(vault.load()!!, Charsets.UTF_8)).getString("identity")),
            )
        encoded.position(Int.SIZE_BYTES + encoded.int)
        val publicBytes = ByteArray(encoded.remaining()).also(encoded::get)
        val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(publicBytes))
        val address = UrnetworkBase58.encode(publicBytes.takeLast(32).toByteArray())
        assertEquals(address, first.getString("wallet_address"))
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(publicKey)
        verifier.update("  URnetwork\nChallenge one — 1  ".toByteArray(Charsets.UTF_8))
        assertTrue(verifier.verify(Base64.getDecoder().decode(first.getString("wallet_signature"))))
    }

    @Test
    fun `invalid challenge cannot trigger sign in or account creation`() {
        for (result in listOf("{}", """{"message_template":" "}""", """{"error":{"message":"denied"}}""")) {
            val native = FakeNative()
            native.challengeResult = result
            assertThrows(IllegalStateException::class.java) {
                UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
            }
            assertEquals(1, native.challenges.size)
            assertTrue(native.loginArgs.isEmpty())
            assertTrue(native.createArgs.isEmpty())
            assertEquals(listOf(3L, 2L, 1L), native.released)
            assertEquals(listOf(2L, 0L), native.activeSpaces)
        }
    }

    @Test
    fun `runtime session fields are never persisted to the credential vault`() {
        val native = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        val persisted = JSONObject(String(vault.load()!!, Charsets.UTF_8))
        assertFalse(persisted.has("clientJwt"))
        assertFalse(persisted.has("byJwt"))
        assertFalse(persisted.has("networkSpaceJson"))
        assertFalse(persisted.has("instanceId"))
        assertFalse(persisted.has("appVersion"))
        assertTrue(persisted.has("identity"))
    }

    @Test
    fun `legacy persisted runtime session fields are removed on startup`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        val old = JSONObject(String(vault.load()!!, Charsets.UTF_8)).put("clientJwt", "old-client")
            .put("instanceId", "old-instance").put("networkSpaceJson", "old-space").put("appVersion", "old-version")
        vault.save(old.toString().toByteArray())
        val second = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(second.api, storage.resolve("second"), "1.0", vault = vault).bootstrap()
        val persisted = JSONObject(String(vault.load()!!, Charsets.UTF_8))
        for (field in listOf("clientJwt", "instanceId", "networkSpaceJson", "appVersion")) {
            assertFalse(persisted.has(field))
        }
        assertTrue(persisted.has("identity"))
    }

    @Test
    fun `authorized session is reused if vault becomes unavailable`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        vault.unavailable = true
        val second = FakeNative(loginError = "temporary failure")
        UrnetworkDesktopAuthBootstrapper(second.api, storage, "1.0", vault = vault).bootstrap()
        assertTrue(second.loginArgs.isEmpty())
        assertTrue(second.createArgs.isEmpty())
        assertEquals(listOf("wallet-jwt"), second.byJwts)
    }

    @Test
    fun `unavailable vault without session never signs up`() {
        vault.unavailable = true
        val native = FakeNative()
        assertThrows(UrnetworkVaultUnavailable::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0", vault = vault).bootstrap()
        }
        assertTrue(native.loginArgs.isEmpty())
        assertTrue(native.createArgs.isEmpty())
    }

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
    fun `cached session installs network credential for another API`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(first.api, storage, "1.0", vault = vault).bootstrap()
        val second = FakeNative(loginError = "offline")
        UrnetworkDesktopAuthBootstrapper(second.api, storage, "1.0", vault = vault).bootstrap()
        assertEquals(listOf("wallet-jwt"), second.byJwts)
        assertTrue(second.loginArgs.isEmpty())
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

    @Test
    fun `legacy device key is migrated before login and preserves wallet`() {
        val first = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(first.api, storage.resolve("source"), "1.0", vault = vault).bootstrap()
        val identity = JSONObject(String(vault.load()!!, Charsets.UTF_8)).getString("identity")
        val legacyDir = storage.resolve("legacy")
        Files.createDirectories(legacyDir)
        val key = legacyDir.resolve("device-keypair.bin")
        Files.write(key, Base64.getDecoder().decode(identity))
        ru.ozero.desktop.settings.DesktopPrivateFiles.secureOwnedFile(key)
        vault.clear()
        val next = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(next.api, legacyDir, "1.0", vault = vault).bootstrap()
        assertEquals(
            first.loginArgs.single().getJSONObject("wallet_auth").getString("wallet_address"),
            next.loginArgs.single().getJSONObject("wallet_auth").getString("wallet_address"),
        )
        assertFalse(Files.exists(key))
        assertTrue(next.createArgs.isEmpty())
    }
}
