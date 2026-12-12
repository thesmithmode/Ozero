package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Pointer
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopAuthBootstrapperTest.FakeNative
import ru.ozero.desktop.engines.urnetwork.UrnetworkNativeApi.AuthCallback
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class UrnetworkAuthRecoveryMatrixTest {
    @TempDir
    lateinit var storage: Path

    private fun start(api: UrnetworkNativeApi, version: String = "1.0") =
        UrnetworkDesktopAuthBootstrapper(api, storage, version) { "new-device" }.bootstrap(true)

    private fun assertReleased(native: FakeNative) {
        assertEquals(listOf(2L, 0L), native.activeSpaces)
        assertEquals(listOf(2L), native.closedSpaces)
        assertEquals(listOf(1L), native.closedManagers)
        assertEquals(listOf(3L, 2L, 1L), native.released)
        assertEquals(1, native.freeMemoryCalls)
    }

    @Test
    fun `wallet challenge creates a named network using the same signed proof`() {
        val native = FakeNative(loginResult = """{"wallet_auth":{},"network":{"by_jwt":" "}}""")
        val session = start(native.api)
        val request = native.createArgs.single()
        assertTrue(request.getBoolean("terms"))
        assertFalse(request.has("guest_mode"))
        assertEquals("new-device", request.getString("network_name"))
        assertTrue(request.getJSONObject("wallet_auth").similar(native.loginArgs.single().getJSONObject("wallet_auth")))
        assertEquals(listOf("guest-jwt"), native.byJwts)
        assertEquals("client-jwt", session.config.clientJwtForRuntime())
        assertEquals(listOf(3L), native.released)
    }

    @Test
    fun `wallet creation errors retry as guest without forwarding identity`() {
        for (invalid in listOf("""{"error":{}}""", "{}", """{"network":{"by_jwt":" "}}""")) {
            val native = FakeNative(loginResult = """{"wallet_auth":{}}""")
            val requests = mutableListOf<JSONObject>()
            val api = object : UrnetworkNativeApi by native.api {
                override fun urnet_api_network_create(
                    api: Long,
                    argsJson: String,
                    callback: AuthCallback,
                    userData: Pointer?,
                ) {
                    requests += JSONObject(argsJson)
                    if (requests.size == 1) callback.invoke(null, invalid, null)
                    else native.api.urnet_api_network_create(api, argsJson, callback, userData)
                }
            }
            start(api)
            assertEquals(2, requests.size)
            assertTrue(requests.first().has("wallet_auth"))
            assertEquals(setOf("guest_mode", "terms"), requests.last().keySet())
            assertTrue(requests.last().getBoolean("guest_mode"))
            assertEquals(listOf("guest-jwt"), native.byJwts)
        }
    }

    @Test
    fun `blank and missing credentials retain both rejection causes and release all handles`() {
        for (response in listOf("{}", """{"network":{"by_jwt":" "}}""")) {
            val native = FakeNative(loginResult = response, guestResult = response)
            val failure = assertThrows(IllegalStateException::class.java) { start(native.api) }
            assertEquals("URnetwork guest network returned no credential", failure.cause?.message)
            assertEquals(
                "URnetwork wallet sign-in did not return a network credential",
                failure.cause?.suppressed?.single()?.message,
            )
            assertTrue(native.byJwts.isEmpty())
            assertReleased(native)
        }
    }

    @Test
    fun `invalid client replies never publish a session or surface server details`() {
        val responses = listOf(
            null to "returned no response",
            """{"error":{"detail":"private"}}""" to "was rejected",
            """{"by_client_jwt":" "}""" to "returned no credential",
        )
        for ((response, reason) in responses) {
            val native = FakeNative(loginResult = LOGIN, clientResult = response)
            val failure = assertThrows(IllegalStateException::class.java) { start(native.api) }
            assertEquals("URnetwork client authentication $reason", failure.message)
            assertReleased(native)
        }
    }

    @Test
    fun `post authentication validation releases the space without discarding device identity`() {
        val native = FakeNative(loginResult = LOGIN)
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_new_id(): Pointer? = null
        }
        val missing = assertThrows(IllegalStateException::class.java) { start(api) }
        assertEquals("URnetwork could not allocate a device instance ID", missing.message)
        assertReleased(native)
        val next = FakeNative(loginResult = LOGIN)
        val invalid = assertThrows(IllegalStateException::class.java) { start(next.api, " ") }
        assertEquals("URnetwork bootstrap returned invalid runtime fields", invalid.message)
        assertReleased(next)
        val retry = FakeNative(loginResult = LOGIN)
        start(retry.api)
        assertTrue(native.loginArgs.single().similar(retry.loginArgs.single()))
    }

    @Test
    fun `interruption before a delayed authentication callback rolls back and permits a fresh attempt`() {
        val native = FakeNative()
        val entered = CountDownLatch(1)
        val pending = AtomicReference<AuthCallback>()
        val failure = AtomicReference<Throwable>()
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_login(api: Long, argsJson: String, callback: AuthCallback, userData: Pointer?) {
                pending.set(callback)
                entered.countDown()
            }
        }
        val worker = thread(isDaemon = true) { runCatching { start(api) }.onFailure(failure::set) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        } finally {
            worker.interrupt()
            worker.join(5_000)
            pending.get()?.invoke(null, LOGIN, null)
        }
        assertFalse(worker.isAlive)
        assertTrue(failure.get() is InterruptedException)
        assertTrue(native.byJwts.isEmpty())
        assertReleased(native)
        val next = FakeNative(loginResult = LOGIN)
        start(next.api)
        assertEquals(listOf("wallet"), next.byJwts)
    }

    @Test
    fun `native invocation error survives a failed deactivation and memory release`() {
        val native = FakeNative()
        val fatal = IllegalArgumentException("callback registration")
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_login(api: Long, argsJson: String, callback: AuthCallback, userData: Pointer?) {
                throw fatal
            }

            override fun urnet_network_space_manager_set_active_network_space(manager: Long, space: Long) {
                native.api.urnet_network_space_manager_set_active_network_space(manager, space)
                if (space == 0L) error("deactivation failed")
            }

            override fun urnet_free_memory() {
                native.api.urnet_free_memory()
                error("memory cleanup failed")
            }
        }
        assertSame(fatal, assertThrows(IllegalArgumentException::class.java) { start(api) })
        assertReleased(native)
    }

    @Test
    fun `corruption of the stored public key stops before login without overwriting the identity`() {
        val native = FakeNative(loginResult = LOGIN)
        start(native.api)
        val key = storage.resolve("device-keypair.bin")
        val bytes = Files.readAllBytes(key)
        val publicOffset = Int.SIZE_BYTES + java.nio.ByteBuffer.wrap(bytes).int
        val damaged = bytes.copyOf(publicOffset + 1)
        Files.write(key, damaged)
        val retry = FakeNative()
        assertThrows(java.security.spec.InvalidKeySpecException::class.java) { start(retry.api) }
        assertTrue(retry.loginArgs.isEmpty())
        assertTrue(damaged.contentEquals(Files.readAllBytes(key)))
        assertReleased(retry)
    }

    companion object {
        private const val LOGIN = """{"network":{"by_jwt":"wallet"}}"""
    }
}
