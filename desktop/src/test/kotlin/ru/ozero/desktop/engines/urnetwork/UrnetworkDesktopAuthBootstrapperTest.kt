package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UrnetworkDesktopAuthBootstrapperTest {
    @TempDir
    lateinit var storage: Path

    internal class FakeNative(
        val loginError: String? = null,
        val loginResult: String? = null,
        val guestResult: String = """{"network":{"by_jwt":"guest-jwt"}}""",
        val managerHandle: Long = 1L,
        val spaceHandle: Long = 2L,
        val apiHandle: Long = 3L,
        val clientResult: String? = """{"by_client_jwt":"client-jwt"}""",
        val clientError: String? = null,
    ) {
        val loginArgs = mutableListOf<JSONObject>()
        val createArgs = mutableListOf<JSONObject>()
        val byJwts = mutableListOf<String>()
        val closedSpaces = mutableListOf<Long>()
        val closedManagers = mutableListOf<Long>()
        val released = mutableListOf<Long>()
        val activeSpaces = mutableListOf<Long>()
        var freeMemoryCalls = 0

        private fun text(value: String): Pointer = Memory(value.toByteArray().size + 1L).apply { setString(0, value) }

        val api: UrnetworkNativeApi = Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader,
            arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "urnet_new_network_space_manager" -> managerHandle
                "urnet_network_space_manager_update_network_space_values" -> spaceHandle
                "urnet_network_space_get_api" -> apiHandle
                "urnet_network_space_manager_set_active_network_space" -> {
                    activeSpaces += args[1] as Long
                    null
                }
                "urnet_network_space_close" -> {
                    closedSpaces += args[0] as Long
                    1.toByte()
                }
                "urnet_network_space_manager_close" -> {
                    closedManagers += args[0] as Long
                    1.toByte()
                }
                "urnet_api_auth_login" -> {
                    loginArgs += JSONObject(args[1] as String)
                    (args[2] as UrnetworkNativeApi.AuthCallback).invoke(null, loginResult, loginError)
                    null
                }
                "urnet_api_network_create" -> {
                    val create = JSONObject(args[1] as String)
                    createArgs += create
                    (args[2] as UrnetworkNativeApi.AuthCallback).invoke(null, guestResult, null)
                    null
                }
                "urnet_api_set_by_jwt" -> {
                    byJwts += args[1] as String
                    null
                }
                "urnet_api_auth_network_client_sync" -> {
                    if (clientError != null) (args[2] as com.sun.jna.ptr.PointerByReference).value = text(clientError)
                    clientResult?.let(::text)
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
    fun `wallet sign-in uses the SDK wallet field names`() {
        val native = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")

        UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)

        val wallet = native.loginArgs.single().getJSONObject("wallet_auth")
        assertEquals(setOf("public_key", "message", "signature", "blockchain"), wallet.keySet())
        assertEquals("ozero-auth-v1:" + wallet.getString("public_key"), wallet.getString("message"))
        assertEquals("solana", wallet.getString("blockchain"))
        assertEquals(listOf("wallet-jwt"), native.byJwts)
        assertTrue(native.createArgs.isEmpty())
    }

    @Test
    fun `rejected wallet sign-in falls back to a guest network like Android`() {
        val native = FakeNative(loginError = "400 Bad Request: invalid wallet address")

        UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)

        val guest = native.createArgs.single()
        assertEquals(true, guest.getBoolean("terms"))
        assertEquals(true, guest.getBoolean("guest_mode"))
        assertEquals(listOf("guest-jwt"), native.byJwts)
    }

    @Test
    fun `failed guest fallback reports both causes`() {
        val native = FakeNative(
            loginError = "400 Bad Request: invalid wallet address",
            guestResult = """{"error":{"message":"denied"}}""",
        )

        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)
        }

        assertEquals(
            "URnetwork guest network was rejected " +
                "(wallet: URnetwork authentication request failed: 400 Bad Request: invalid wallet address)",
            error.message,
        )
    }

    @Test
    fun `terms must be accepted before storage or native calls`() {
        val native = FakeNative()

        val error = assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = false)
        }

        assertEquals("URnetwork terms must be accepted before account bootstrap", error.message)
        assertTrue(native.loginArgs.isEmpty())
        assertTrue(native.activeSpaces.isEmpty())
    }

    @Test
    fun `manager creation failure stops before allocating other native handles`() {
        val native = FakeNative(managerHandle = 0L)

        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)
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
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)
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
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)
        }

        assertEquals("URnetwork authentication API is unavailable", error.message)
        assertEquals(listOf(2L, 0L), native.activeSpaces)
        assertEquals(listOf(2L), native.closedSpaces)
        assertEquals(listOf(1L), native.closedManagers)
        assertEquals(1, native.freeMemoryCalls)
    }

    @Test
    fun `client authentication error releases api then rolls back network space`() {
        val native = FakeNative(clientError = "client token denied")

        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)
        }

        assertEquals("URnetwork client authentication failed", error.message)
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
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)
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
                UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)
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
            UrnetworkDesktopAuthBootstrapper(native.api, storage, "1.0").bootstrap(termsAccepted = true)
        }

        assertEquals("Stored URnetwork identity is too large", error.message)
        assertTrue(native.loginArgs.isEmpty())
        assertEquals(listOf(3L, 2L, 1L), native.released)
    }

    @Test
    fun `bootstrap reuses the saved device identity and deterministic wallet signature`() {
        val firstNative = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(firstNative.api, storage, "1.0").bootstrap(termsAccepted = true)
        val firstWallet = firstNative.loginArgs.single().getJSONObject("wallet_auth")

        val secondNative = FakeNative(loginResult = """{"network":{"by_jwt":"wallet-jwt"}}""")
        UrnetworkDesktopAuthBootstrapper(secondNative.api, storage, "1.0").bootstrap(termsAccepted = true)
        val secondWallet = secondNative.loginArgs.single().getJSONObject("wallet_auth")

        assertEquals(firstWallet.getString("public_key"), secondWallet.getString("public_key"))
        assertEquals(firstWallet.getString("signature"), secondWallet.getString("signature"))
        assertTrue(Files.size(storage.resolve("device-keypair.bin")) > 0)
    }
}
