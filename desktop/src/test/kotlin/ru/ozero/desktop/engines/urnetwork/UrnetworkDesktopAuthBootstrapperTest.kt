package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.lang.reflect.Proxy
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

    private class FakeNative(
        val loginError: String? = null,
        val loginResult: String? = null,
        val guestResult: String = """{"network":{"by_jwt":"guest-jwt"}}""",
    ) {
        val loginArgs = mutableListOf<JSONObject>()
        val createArgs = mutableListOf<JSONObject>()
        val byJwts = mutableListOf<String>()

        private fun text(value: String): Pointer = Memory(value.toByteArray().size + 1L).apply { setString(0, value) }

        val api: UrnetworkNativeApi = Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader,
            arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "urnet_new_network_space_manager" -> 1L
                "urnet_network_space_manager_update_network_space_values" -> 2L
                "urnet_network_space_get_api" -> 3L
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
                "urnet_api_auth_network_client_sync" -> text("""{"by_client_jwt":"client-jwt"}""")
                "urnet_new_id" -> text("instance-1")
                "urnet_release" -> 1.toByte()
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
}
