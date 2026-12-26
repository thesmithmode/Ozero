package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Pointer
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopAuthBootstrapperTest.FakeNative
import ru.ozero.desktop.engines.urnetwork.UrnetworkNativeApi.AuthCallback
import ru.ozero.desktop.settings.DesktopPrivateFiles
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class UrnetworkAuthRecoveryMatrixTest {
    @TempDir
    lateinit var storage: Path

    @Test
    fun `invalid stored identity lengths stop before any credential request`() {
        val key = storage.resolve("device-keypair.bin")
        Files.createFile(key)
        DesktopPrivateFiles.secureOwnedFile(key)
        for (length in listOf(-1, 0, 4097, 2)) {
            val invalid = ByteBuffer.allocate(6).putInt(length).putShort(0).array()
            Files.write(key, invalid)
            val native = FakeNative(loginResult = LOGIN)
            val failure = assertThrows(IllegalArgumentException::class.java) { start(native.api) }
            assertEquals("Stored URnetwork identity is invalid", failure.message)
            assertTrue(native.challenges.isEmpty())
            assertTrue(Files.readAllBytes(key).contentEquals(invalid))
            assertReleased(native)
        }
    }

    @Test
    fun `blank and rejected wallet replies fall back without retaining partial credentials`() {
        for (reply in listOf("", "   ", """{"error":{"message":"denied"}}""", """{"network":{}}""")) {
            val native = FakeNative(loginResult = reply)
            val result = start(native.api)
            assertEquals("client-jwt", result.config.clientJwtForRuntime())
            assertEquals(listOf("guest-jwt"), native.byJwts)
            assertTrue(native.createArgs.single().getBoolean("guest_mode"))
        }
    }

    @Test
    fun `blank device identifier is released and rejected before publishing the session`() {
        val native = FakeNative(loginResult = LOGIN)
        com.sun.jna.Memory(4).use { id ->
            id.setString(0, " ")
            var freed = false
            val api = object : UrnetworkNativeApi by native.api {
                override fun urnet_new_id(): Pointer = id

                override fun urnet_free_string(value: Pointer?) {
                    if (value == id) freed = true
                }
            }
            val failure = assertThrows(IllegalStateException::class.java) { start(api) }
            assertEquals("URnetwork could not allocate a device instance ID", failure.message)
            assertTrue(freed)
            assertReleased(native)
        }
    }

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
    fun `unbound wallet needs a new signed challenge for creation and only one for later login`() {
        val native = FakeNative(loginResult = """{"wallet_auth":{},"network":{"by_jwt":" "}}""")
        native.challengeResponse = { number -> challenge(number) }
        val session = start(native.api)
        val request = native.createArgs.single()
        assertTrue(request.getBoolean("terms"))
        assertFalse(request.has("guest_mode"))
        assertEquals("new-device", request.getString("network_name"))
        val login = native.loginArgs.single().getJSONObject("wallet_auth")
        val create = request.getJSONObject("wallet_auth")
        assertEquals(2, native.challenges.size)
        assertTrue(native.challenges.first().similar(native.challenges.last()))
        assertEquals(login.getString("wallet_address"), create.getString("wallet_address"))
        assertEquals(login.getString("blockchain"), create.getString("blockchain"))
        assertNotEquals(login.getString("wallet_signature"), create.getString("wallet_signature"))
        verifyProof(login, 1)
        verifyProof(create, 2)
        assertEquals(listOf("guest-jwt"), native.byJwts)
        assertEquals("client-jwt", session.config.clientJwtForRuntime())
        assertEquals(listOf(3L), native.released)

        val returning = FakeNative(loginResult = LOGIN)
        returning.challengeResponse = { challenge(3) }
        start(returning.api)
        assertEquals(1, returning.challenges.size)
        assertTrue(returning.createArgs.isEmpty())
        assertEquals(listOf("wallet"), returning.byJwts)
        val repeated = returning.loginArgs.single().getJSONObject("wallet_auth")
        assertEquals(login.getString("wallet_address"), repeated.getString("wallet_address"))
        verifyProof(repeated, 3)
    }

    private fun challenge(number: Int): String = JSONObject()
        .put("message_template", "Sign in to URnetwork\nChallenge: test-$number\nTimestamp: 1700000000")
        .toString()

    private fun verifyProof(proof: JSONObject, number: Int) {
        val expected = JSONObject(challenge(number)).getString("message_template")
        assertEquals(expected, proof.getString("wallet_message"))
        val record = ByteBuffer.wrap(Files.readAllBytes(storage.resolve("device-keypair.bin")))
        record.position(Int.SIZE_BYTES + record.int)
        val key = X509EncodedKeySpec(ByteArray(record.remaining()).also(record::get))
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(key))
        verifier.update(expected.toByteArray(Charsets.UTF_8))
        assertTrue(verifier.verify(Base64.getDecoder().decode(proof.getString("wallet_signature"))))
    }

    @Test
    fun `a rejected second challenge never creates a wallet or guest network`() {
        val native = FakeNative(loginResult = """{"wallet_auth":{}}""")
        native.challengeResponse = { if (it == 1) challenge(it) else """{"error":{"message":"denied"}}""" }
        val failure = assertThrows(IllegalStateException::class.java) { start(native.api) }
        assertEquals("URnetwork auth: action=challenge category=rejected", failure.message)
        assertEquals(2, native.challenges.size)
        verifyProof(native.loginArgs.single().getJSONObject("wallet_auth"), 1)
        assertTrue(native.createArgs.isEmpty())
        assertTrue(native.byJwts.isEmpty())
        assertReleased(native)
    }

    @Test
    fun `a repeated challenge from the server stops signup without resubmitting its proof`() {
        val native = FakeNative(loginResult = """{"wallet_auth":{}}""")
        native.challengeResponse = { challenge(1) }
        val failure = assertThrows(IllegalStateException::class.java) { start(native.api) }
        assertEquals("URnetwork wallet challenge was already used", failure.message)
        assertEquals(2, native.challenges.size)
        verifyProof(native.loginArgs.single().getJSONObject("wallet_auth"), 1)
        assertTrue(native.createArgs.isEmpty())
        assertTrue(native.byJwts.isEmpty())
        assertReleased(native)
    }

    @Test
    fun `wallet creation errors retry as guest without forwarding identity`() {
        for (invalid in listOf("""{"error":{}}""", "{}", """{"network":{"by_jwt":" "}}""")) {
            val native = FakeNative(loginResult = """{"wallet_auth":{}}""")
            native.challengeResponse = { number -> challenge(number) }
            val requests = mutableListOf<JSONObject>()
            val api = object : UrnetworkNativeApi by native.api {
                override fun urnet_api_network_create(
                    api: Long,
                    argsJson: String,
                    callback: AuthCallback,
                    userData: Pointer?,
                ) {
                    requests += JSONObject(argsJson)
                    if (requests.size == 1) {
                        callback.invoke(userData, invalid, null)
                    } else {
                        native.api.urnet_api_network_create(api, argsJson, callback, userData)
                    }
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
            null to "URnetwork auth: action=client category=invalid_response",
            """{"error":{"detail":"private"}}""" to "URnetwork auth: action=client category=rejected",
            """{"by_client_jwt":" "}""" to "URnetwork client authentication returned no credential",
        )
        for ((response, expected) in responses) {
            val native = FakeNative(loginResult = LOGIN, clientResult = response)
            val failure = assertThrows(IllegalStateException::class.java) { start(native.api) }
            assertEquals(expected, failure.message)
            fun checkSafe(error: Throwable) {
                val message = error.message.orEmpty()
                assertFalse(message.contains("private"))
                if (response != null) assertFalse(message.contains(response))
                error.cause?.let(::checkSafe)
                error.suppressed.forEach(::checkSafe)
            }
            checkSafe(failure)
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
        val pending = AtomicReference<() -> Unit>()
        val failure = AtomicReference<Throwable>()
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_login(api: Long, argsJson: String, callback: AuthCallback, userData: Pointer?) {
                pending.set { callback.invoke(userData, LOGIN, null) }
                entered.countDown()
            }
        }
        val worker = thread(isDaemon = true) { runCatching { start(api) }.onFailure(failure::set) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        } finally {
            worker.interrupt()
            worker.join(5_000)
            pending.get()?.invoke()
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
    fun `late challenge after timeout cannot complete the next request or replace its signature`() {
        val native = FakeNative(loginResult = LOGIN)
        var staleCallback: AuthCallback? = null
        var staleToken: Pointer? = null
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_wallet_challenge(
                api: Long,
                argsJson: String,
                callback: AuthCallback,
                userData: Pointer?,
            ) {
                if (staleCallback == null) {
                    staleCallback = callback
                    staleToken = checkNotNull(userData)
                    return
                }
                assertSame(staleCallback, callback)
                assertNotEquals(staleToken, userData)
                callback.invoke(staleToken, null, "expired")
                callback.invoke(userData, challenge(2), null)
            }
        }
        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(api, storage, "1.0", authTimeoutMillis = 10).bootstrap(true)
        }
        assertEquals("URnetwork auth: action=challenge category=timeout", error.message)
        assertReleased(native)
        assertTrue(native.createArgs.isEmpty())
        start(api)
        assertEquals(listOf("wallet"), native.byJwts)
        assertEquals(1, native.loginArgs.size)
        verifyProof(native.loginArgs.single().getJSONObject("wallet_auth"), 2)
    }

    @Test
    fun `client auth timeout ignores a late credential and allows a fresh request`() {
        val native = FakeNative(loginResult = LOGIN)
        var staleCallback: AuthCallback? = null
        var staleToken: Pointer? = null
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_network_client(
                api: Long,
                argsJson: String,
                callback: AuthCallback,
                userData: Pointer?,
            ) {
                if (staleCallback == null) {
                    staleCallback = callback
                    staleToken = checkNotNull(userData)
                    return
                }
                assertSame(staleCallback, callback)
                assertNotEquals(staleToken, userData)
                callback.invoke(staleToken, """{"by_client_jwt":"stale"}""", null)
                callback.invoke(userData, """{"by_client_jwt":"fresh"}""", null)
            }
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(api, storage, "1.0", authTimeoutMillis = 10).bootstrap(true)
        }
        assertEquals("URnetwork auth: action=client category=timeout", failure.message)
        assertTrue(native.createArgs.isEmpty())
        assertReleased(native)
        assertEquals("fresh", start(api).config.clientJwtForRuntime())
    }

    @Test
    fun `interrupting pending client auth releases its owners and ignores its late callback`() {
        val native = FakeNative(loginResult = LOGIN)
        val entered = CountDownLatch(1)
        val pending = AtomicReference<() -> Unit>()
        val failure = AtomicReference<Throwable>()
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_network_client(
                api: Long,
                argsJson: String,
                callback: AuthCallback,
                userData: Pointer?,
            ) {
                pending.set { callback.invoke(userData, """{"by_client_jwt":"late"}""", null) }
                entered.countDown()
            }
        }
        val worker = thread(isDaemon = true) { runCatching { start(api) }.onFailure(failure::set) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        } finally {
            worker.interrupt()
            worker.join(5_000)
            pending.get()?.invoke()
        }
        assertFalse(worker.isAlive)
        assertTrue(failure.get() is InterruptedException)
        assertTrue(native.createArgs.isEmpty())
        assertReleased(native)
        assertEquals("client-jwt", start(FakeNative(loginResult = LOGIN).api).config.clientJwtForRuntime())
    }

    @Test
    fun `wallet transport failure does not create a guest network or expose SDK details`() {
        val native = FakeNative(loginResult = LOGIN)
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_login(api: Long, argsJson: String, callback: AuthCallback, userData: Pointer?) {
                callback.invoke(userData, null, "credential=private")
            }
        }
        val failure = assertThrows(IllegalStateException::class.java) { start(api) }
        assertEquals("URnetwork auth: action=login category=unavailable", failure.message)
        assertTrue(native.createArgs.isEmpty())
        assertReleased(native)
    }

    @Test
    fun `wallet login timeout stops before creating another network`() {
        val native = FakeNative(loginResult = LOGIN)
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_login(
                api: Long,
                argsJson: String,
                callback: AuthCallback,
                userData: Pointer?,
            ) = Unit
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            UrnetworkDesktopAuthBootstrapper(api, storage, "1.0", authTimeoutMillis = 10).bootstrap(true)
        }
        assertEquals("URnetwork auth: action=login category=timeout", failure.message)
        assertTrue(native.createArgs.isEmpty())
        assertReleased(native)
    }

    @Test
    fun `native invocation failure retains cleanup until deactivation and memory release succeed`() {
        val native = FakeNative()
        val fatal = IllegalArgumentException("callback registration")
        var failDeactivation = true
        var failFree = true
        val api = object : UrnetworkNativeApi by native.api {
            override fun urnet_api_auth_login(api: Long, argsJson: String, callback: AuthCallback, userData: Pointer?) {
                throw fatal
            }

            override fun urnet_network_space_manager_set_active_network_space(manager: Long, space: Long) {
                if (space == 0L && failDeactivation) {
                    failDeactivation = false
                    error("deactivation failed")
                }
                native.api.urnet_network_space_manager_set_active_network_space(manager, space)
            }

            override fun urnet_free_memory() {
                if (failFree) {
                    failFree = false
                    error("memory cleanup failed")
                }
                native.api.urnet_free_memory()
            }
        }
        val failure = assertThrows(UrnetworkStartupCleanupException::class.java) { start(api) }
        assertSame(fatal, failure.cause)
        assertTrue(native.closedManagers.isEmpty())
        assertThrows(IllegalStateException::class.java) { failure.pendingCleanup.close() }
        failure.pendingCleanup.close()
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
