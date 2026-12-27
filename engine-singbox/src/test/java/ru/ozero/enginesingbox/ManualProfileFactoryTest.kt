package ru.ozero.enginesingbox

import android.content.Context
import io.mockk.mockk
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.ManualProfileBean
import java.io.File
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ManualProfileFactoryTest {
    private val context = mockk<Context>()
    private val config = EngineConfig.Singbox(
        byteArrayOf(), PersistedProtocol.ENTERPRISE_VPN.id, profileId = 12L, proxyMode = true,
    )

    @Test
    fun `factory requires an executable path for enterprise profiles`() {
        val bean = testEnterpriseBean()
        assertFailsWith<IllegalStateException> { manualProfileSession(context, null, bean, config) }
        val session = manualProfileSession(context, File("endpoint"), bean, config)
        assertIs<EnterpriseVpnSession>(session)
        assertFalse(session.isReady())
    }

    @Test
    fun `factory selects each supported local proxy and rejects unknown protocols`() {
        for (protocol in listOf("tor", "psiphon")) {
            val bean = LocalProxyBean().apply { this.protocol = protocol }
            val session = manualProfileSession(context, null, bean, config)
            assertIs<LocalProxyProfileSession>(session)
            assertFalse(session.isReady())
        }
        val unsupported = LocalProxyBean().apply { protocol = "other" }
        assertFailsWith<IllegalStateException> { manualProfileSession(context, null, unsupported, config) }
    }

    @Test
    fun `factory rejects an unsupported manual profile subtype`() {
        val unknown = object : ManualProfileBean() {}
        assertFailsWith<IllegalStateException> { manualProfileSession(context, null, unknown, config) }
    }
}
