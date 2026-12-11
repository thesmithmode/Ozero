package ru.ozero.enginegfvpn

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GfVpnEngineUnavailableSdkTest {
    @Test
    fun `missing bundled runtime hides manual config and rejects standalone start`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val context = TestContext(app)
        val engine = GfVpnEngine(context)

        assertNull(engine.buildManualConfig(null))
        assertTrue(engine.capabilities.supportsTcp)
        assertTrue(!engine.capabilities.supportsUdp)

        val result = engine.start(EngineConfig.GfVpn, Upstream.None)
        assertEquals(
            StartResult.Failure("Bundled gfVPN runtime unavailable on this build or device"),
            result,
        )

        engine.stop()
    }

    private class TestContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
    }
}
