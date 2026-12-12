package ru.ozero.enginegfvpn

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Looper
import android.os.Message
import android.os.Messenger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GfVpnRuntimeLifecycleTest {
    @Test
    fun `successful bind starts authenticated session and stops it cleanly`() {
        val app = RuntimeEnvironment.getApplication()
        var boundConnection: ServiceConnection? = null
        val context = TestContext(app) { connection ->
            boundConnection = connection
            true
        }
        val requests = mutableListOf<Int>()
        val remote = Messenger(
            android.os.Handler(Looper.getMainLooper()) { request ->
                requests += request.what
                when (request.what) {
                    GfVpnProcessService.START, GfVpnProcessService.STOP -> {
                        val response = Message.obtain(null, GfVpnProcessService.RESULT)
                        response.arg1 = request.arg1
                        response.data = Bundle().apply {
                            putInt("requestId", request.arg1)
                            putBoolean("ok", true)
                            if (request.what == GfVpnProcessService.START) {
                                putInt("port", 1080)
                                putString("username", "test-user")
                                putString("password", "test-password")
                            }
                        }
                        request.replyTo.send(response)
                    }
                }
                true
            },
        )
        val runtime = GfVpnRuntime(context)

        val started = runtime.start("RU", "client-test")
        shadowOf(Looper.getMainLooper()).idle()
        boundConnection!!.onServiceConnected(
            ComponentName(app, GfVpnProcessService::class.java),
            remote.binder,
        )
        shadowOf(Looper.getMainLooper()).idle()

        val session = started.get(1, TimeUnit.SECONDS)
        assertEquals(1080, session.port)
        assertEquals("test-user", session.username)
        assertTrue(session.toString().contains("redacted"))

        val stopped = runtime.stop()
        shadowOf(Looper.getMainLooper()).idle()
        stopped.get(1, TimeUnit.SECONDS)
        assertEquals(listOf(GfVpnProcessService.START, GfVpnProcessService.STOP, GfVpnProcessService.ABORT), requests)
    }

    @Test
    fun `bind failure releases pending request and rejects queued follow up`() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = GfVpnRuntime(TestContext(app) { false })

        val started = runtime.start("RU", "client-test")
        val probe = runtime.probe()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Cannot bind gfVPN process", failure(started).message)
        assertEquals("Invalid runtime state", failure(probe).message)
    }

    private fun failure(future: CompletableFuture<*>): Throwable =
        try {
            future.get(1, TimeUnit.SECONDS)
            throw AssertionError("Expected request to fail")
        } catch (error: ExecutionException) {
            error.cause ?: error
        }

    private class TestContext(
        base: Context,
        private val bind: (ServiceConnection) -> Boolean,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean = bind(connection)
    }
}
