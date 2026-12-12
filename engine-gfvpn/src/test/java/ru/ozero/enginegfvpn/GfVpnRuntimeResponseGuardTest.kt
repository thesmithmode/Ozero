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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GfVpnRuntimeResponseGuardTest {
    @Test
    fun `stale response cannot complete a newer pending operation`() {
        val app = RuntimeEnvironment.getApplication()
        var boundConnection: ServiceConnection? = null
        var replies: Messenger? = null
        val context = TestContext(app) { connection ->
            boundConnection = connection
            true
        }
        val remote = Messenger(
            android.os.Handler(Looper.getMainLooper()) { request ->
                replies = request.replyTo
                true
            },
        )
        val runtime = GfVpnRuntime(context)
        val start = runtime.start("RU", "client-test")
        shadowOf(Looper.getMainLooper()).idle()
        boundConnection!!.onServiceConnected(
            ComponentName(app, GfVpnProcessService::class.java),
            remote.binder,
        )
        shadowOf(Looper.getMainLooper()).idle()

        val stale = Message.obtain(null, GfVpnProcessService.RESULT).apply {
            data = sessionResult(requestId = 0)
        }
        replies!!.send(stale)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("a reply for an old request must be ignored", start.isDone)

        val current = Message.obtain(null, GfVpnProcessService.RESULT).apply {
            data = sessionResult(requestId = 1)
        }
        replies!!.send(current)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(start.isDone)
        assertEquals(1080, start.get(1, TimeUnit.SECONDS).port)
        runtime.close()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun sessionResult(requestId: Int) = Bundle().apply {
        putInt("requestId", requestId)
        putBoolean("ok", true)
        putInt("port", 1080)
        putString("username", "test-user")
        putString("password", "test-password")
    }

    private class TestContext(
        base: Context,
        private val bind: (ServiceConnection) -> Boolean,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean = bind(connection)
    }
}
