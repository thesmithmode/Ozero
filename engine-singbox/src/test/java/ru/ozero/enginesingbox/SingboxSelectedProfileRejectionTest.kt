package ru.ozero.enginesingbox

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean

class SingboxSelectedProfileRejectionTest {
    @Test
    fun `a saved VLESS profile with an invalid port cannot start either service mode`() = runTest {
        val context = mockk<Context>(relaxed = true)
        val engine = SingboxEngine(context, mockk(), mockk(), mockk())
        val bean = VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = "node.invalid"
            serverPort = 0
            type = "tcp"
            security = "none"
        }
        val config = EngineConfig.Singbox(
            KryoSerializer.serialize(bean),
            SingboxEngine.PROTOCOL_VLESS,
            profileId = 77L,
        )
        assertEquals(StartResult.Failure("profile rejected: INVALID_PORT"), engine.start(config, Upstream.None))
        assertEquals(
            StartResult.Failure("chain selected profile rejected: INVALID_PORT"),
            engine.start(config.copy(proxyMode = true), Upstream.None),
        )
        assertEquals(ExitNodeStrategy.Unavailable("sing-box SOCKS probe unavailable"), engine.exitNodeStrategy(0))
        engine.stop()
        verify(exactly = 0) { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) }
        verify(exactly = 0) { context.unbindService(any()) }
    }
}
