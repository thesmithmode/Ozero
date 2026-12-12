package ru.ozero.engineurnetwork.auth

import android.app.Application
import android.util.Base64
import com.bringyour.sdk.Api
import com.bringyour.sdk.AuthLoginResult
import com.bringyour.sdk.AuthLoginResultError
import com.bringyour.sdk.AuthLoginResultNetwork
import com.bringyour.sdk.AuthNetworkClientError
import com.bringyour.sdk.AuthNetworkClientResult
import com.bringyour.sdk.NetworkCreateResult
import com.bringyour.sdk.NetworkCreateResultError
import com.bringyour.sdk.NetworkCreateResultNetwork
import com.bringyour.sdk.NetworkSpace
import com.bringyour.sdk.WalletAuthArgs
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.UrnetworkDefaults
import ru.ozero.engineurnetwork.UrnetworkRuntime
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RealUrnetworkAuthSessionTest {
    private val app = mockk<Application> {
        every { filesDir } returns File(".")
        every { getSystemService(any<String>()) } returns null
    }
    private val service = RealUrnetworkAuthService(app)
    private val api = Api()
    private lateinit var space: NetworkSpace
    private var signed: String? = null
    private val identity = object : UrnetworkDeviceIdentity {
        override suspend fun pubkeyBase58() = "public"
        override suspend fun sign(message: ByteArray): ByteArray {
            signed = message.decodeToString()
            return byteArrayOf(1, 2, 3)
        }
    }

    private fun session(block: suspend () -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            space = UrnetworkRuntime.ensure(app)
            space.api = api
            block()
        } finally {
            try {
                UrnetworkRuntime.release()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private fun walletSession(block: suspend () -> Unit) = session {
        mockkStatic(Base64::class)
        try {
            every { Base64.encodeToString(any<ByteArray>(), Base64.NO_WRAP) } answers {
                java.util.Base64.getEncoder().encodeToString(firstArg<ByteArray>())
            }
            block()
        } finally {
            unmockkStatic(Base64::class)
        }
    }

    @Test
    fun `missing API blocks every flow before signing and blank client input fails first`() = session {
        space.api = null
        assertEquals(GuestJwtResult.Error("api null after runtime init"), service.acquireGuestJwt())
        assertEquals(ClientJwtResult.Error("byJwt is blank"), service.acquireClientJwt(" "))
        assertEquals(ClientJwtResult.Error("api null"), service.acquireClientJwt("session"))
        assertEquals(
            DeviceWalletJwtResult.Error("api null after runtime init"),
            service.acquireDeviceWalletJwt(identity, "network"),
        )
        assertNull(signed)
    }

    @Test
    fun `guest creates only a guest network and client receives the returned session`() = session {
        api.create = { args, callback ->
            assertTrue(args.terms)
            assertTrue(args.guestMode)
            assertNull(args.walletAuth)
            callback.result(NetworkCreateResult(NetworkCreateResultNetwork("session")), null)
        }
        api.client = { args, callback ->
            assertEquals("session", api.byJwt)
            assertEquals("session", space.asyncLocalState.localState?.byJwt)
            assertEquals(UrnetworkDefaults.DEVICE_DESCRIPTION, args.description)
            assertEquals(UrnetworkDefaults.DEVICE_SPEC, args.deviceSpec)
            callback.result(AuthNetworkClientResult("client"), null)
        }

        assertEquals(GuestJwtResult.Success("session"), service.acquireGuestJwt())
        assertEquals(ClientJwtResult.Success("client"), service.acquireClientJwt("session"))
    }

    @Test
    fun `guest distinguishes transport SDK malformed and missing credentials`() = session {
        suspend fun checkFailure(message: String, result: NetworkCreateResult?, error: Exception? = null) {
            api.create = { _, callback -> callback.result(result, error) }
            assertEquals(GuestJwtResult.Error(message), service.acquireGuestJwt())
        }
        checkFailure("networkCreate failed", null, Exception())
        checkFailure("transport", null, Exception("transport"))
        checkFailure("empty response", null)
        checkFailure("unrecognized response", NetworkCreateResult())
        for (message in listOf(null, "denied")) {
            checkFailure(
                message ?: "unknown error",
                NetworkCreateResult(NetworkCreateResultNetwork("ignored"), NetworkCreateResultError(message)),
            )
        }
        for (jwt in listOf(null, "", " ")) {
            checkFailure("server returned empty jwt", NetworkCreateResult(NetworkCreateResultNetwork(jwt)))
        }
        api.create = { _, _ -> throw java.io.IOException() }
        assertEquals(GuestJwtResult.Error("API call failed"), service.acquireGuestJwt())
    }

    @Test
    fun `client handles session write failure and independent SDK errors without local state`() = session {
        api.failSetJwt = true
        assertEquals(
            ClientJwtResult.Error("set api.byJwt failed: session unavailable"),
            service.acquireClientJwt("session"),
        )
        assertEquals("", api.byJwt)
        api.failSetJwt = false
        space.asyncLocalState.localState = null
        suspend fun checkFailure(message: String, result: AuthNetworkClientResult?, error: Exception? = null) {
            api.client = { _, callback -> callback.result(result, error) }
            assertEquals(ClientJwtResult.Error(message), service.acquireClientJwt("session"))
        }
        checkFailure("authNetworkClient failed", null, Exception())
        checkFailure("transport", null, Exception("transport"))
        checkFailure("empty response", null)
        for (message in listOf(null, "denied")) {
            checkFailure(
                message ?: "unknown error",
                AuthNetworkClientResult("ignored", AuthNetworkClientError(message)),
            )
        }
        for (jwt in listOf(null, "", " ")) {
            checkFailure("server returned empty client jwt", AuthNetworkClientResult(jwt))
        }
        api.client = { _, _ -> throw java.io.IOException() }
        assertEquals(ClientJwtResult.Error("API call failed"), service.acquireClientJwt("session"))
        api.client = { _, callback -> callback.result(AuthNetworkClientResult("new"), null) }
        assertEquals(ClientJwtResult.Success("new"), service.acquireClientJwt("session"))
    }

    @Test
    fun `wallet reuses existing network and creates a new network only after an echoed challenge`() = walletSession {
        var proof: WalletAuthArgs? = null
        var creations = 0
        api.create = { args, callback ->
            creations++
            assertSame(proof, args.walletAuth)
            assertTrue(args.terms)
            assertFalse(args.guestMode)
            assertEquals("network", args.networkName)
            assertEquals("", args.userName)
            callback.result(NetworkCreateResult(NetworkCreateResultNetwork("new")), null)
        }
        api.login = { args, callback ->
            val wallet = assertNotNull(args.walletAuth)
            assertEquals("public", wallet.publicKey)
            assertEquals("ozero-auth-v1:public", signed)
            assertEquals(signed, wallet.message)
            assertEquals("AQID", wallet.signature)
            assertEquals("solana", wallet.blockchain)
            callback.result(AuthLoginResult(AuthLoginResultNetwork("existing"), walletAuth = wallet), null)
        }
        assertEquals(
            DeviceWalletJwtResult.Success("existing", false),
            service.acquireDeviceWalletJwt(identity, "network"),
        )
        assertEquals(0, creations)
        api.login = { args, callback ->
            proof = assertNotNull(args.walletAuth)
            callback.result(AuthLoginResult(walletAuth = proof), null)
        }
        assertEquals(DeviceWalletJwtResult.Success("new", true), service.acquireDeviceWalletJwt(identity, "network"))
        assertEquals(1, creations)
    }

    @Test
    fun `wallet never creates a network on signature or login errors and reports creation failures`() = walletSession {
        val unavailable = object : UrnetworkDeviceIdentity by identity {
            override suspend fun sign(message: ByteArray): ByteArray = error("signing unavailable")
        }
        assertEquals(
            DeviceWalletJwtResult.Error("identity sign failed"),
            service.acquireDeviceWalletJwt(unavailable, "network"),
        )
        suspend fun assertFailure(reason: String) {
            assertEquals(DeviceWalletJwtResult.Error(reason), service.acquireDeviceWalletJwt(identity, "network"))
        }
        api.login = { _, _ -> throw java.io.IOException() }
        assertFailure("authLogin: API call failed")
        api.login = { _, cb -> cb.result(null, Exception("offline")) }
        assertFailure("authLogin: offline")
        api.login = { args, cb ->
            cb.result(AuthLoginResult(error = AuthLoginResultError("denied"), walletAuth = args.walletAuth), null)
        }
        assertFailure("authLogin: denied")
        api.login = { args, cb -> cb.result(AuthLoginResult(walletAuth = args.walletAuth), null) }
        api.create = { _, cb -> cb.result(null, Exception("offline")) }
        assertFailure("offline")
        api.create = { _, cb -> cb.result(NetworkCreateResult(error = NetworkCreateResultError("denied")), null) }
        assertFailure("denied")
        api.create = { _, _ -> throw java.io.IOException() }
        assertFailure("API call failed")
    }

    @Test
    fun `storage failure before runtime setup is reported without signing`() = session {
        UrnetworkRuntime.release()
        every { app.filesDir } throws IllegalStateException("no storage")
        val message = "runtime init failed: no storage"
        assertEquals(GuestJwtResult.Error(message), service.acquireGuestJwt())
        assertEquals(ClientJwtResult.Error(message), service.acquireClientJwt("session"))
        assertEquals(DeviceWalletJwtResult.Error(message), service.acquireDeviceWalletJwt(identity, "network"))
        assertNull(signed)
        assertNull(UrnetworkRuntime.space())
    }

    @Test
    fun `transport errors retain details and failed persistence preserves the reply`() = walletSession {
        val state = spyk(checkNotNull(space.asyncLocalState.localState))
        every { state.byJwt = any() } throws IllegalStateException("storage unavailable")
        space.asyncLocalState.localState = state
        api.client = { _, _ -> error("client offline") }
        api.create = { _, _ -> error("create offline") }
        api.login = { _, _ -> error("login offline") }
        assertEquals(ClientJwtResult.Error("client offline"), service.acquireClientJwt("session"))
        assertEquals("session", api.byJwt)
        assertEquals(GuestJwtResult.Error("create offline"), service.acquireGuestJwt())
        assertEquals(
            DeviceWalletJwtResult.Error("authLogin: login offline"),
            service.acquireDeviceWalletJwt(identity, "network"),
        )
        api.login = { args, cb -> cb.result(AuthLoginResult(walletAuth = args.walletAuth), null) }
        assertEquals(
            DeviceWalletJwtResult.Error("create offline"),
            service.acquireDeviceWalletJwt(identity, "network"),
        )
        api.create = { _, cb -> cb.result(NetworkCreateResult(), null) }
        assertEquals(GuestJwtResult.Error("unrecognized response"), service.acquireGuestJwt())
    }

    @Test
    fun `unreadable SDK fields cannot promote an incomplete wallet login to success`() = walletSession {
        val login = spyk(AuthLoginResult())
        val broken = IllegalStateException("released result")
        every { login.network } throws broken
        every { login.walletAuth } throws broken
        api.login = { _, callback -> callback.result(login, null) }
        assertEquals(
            DeviceWalletJwtResult.Error("authLogin: unrecognized authLogin response"),
            service.acquireDeviceWalletJwt(identity, "network"),
        )
        val loginError = spyk(AuthLoginResultError("denied"))
        every { loginError.message } throws broken
        api.login = { _, cb -> cb.result(AuthLoginResult(error = loginError), null) }
        assertEquals(
            DeviceWalletJwtResult.Error("authLogin: authLogin error"),
            service.acquireDeviceWalletJwt(identity, "network"),
        )
        api.login = { args, cb -> cb.result(AuthLoginResult(walletAuth = args.walletAuth), null) }
        val createError = spyk(NetworkCreateResultError("denied"))
        every { createError.message } throws broken
        val reply = spyk(NetworkCreateResult(error = createError))
        every { reply.network } throws broken
        api.create = { _, cb -> cb.result(reply, null) }
        assertEquals(
            DeviceWalletJwtResult.Error("networkCreate error"),
            service.acquireDeviceWalletJwt(identity, "network"),
        )
    }
}
