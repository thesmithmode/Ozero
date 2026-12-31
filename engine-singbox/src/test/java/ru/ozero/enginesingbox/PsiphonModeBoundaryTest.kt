package ru.ozero.enginesingbox

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.LocalProxyBean
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PsiphonModeBoundaryTest {
    @Test
    fun `Psiphon requires proxy mode`() {
        val bean = assertNotNull(
            LocalProxyBean.fromJson(
                """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor","TargetServerEntry":"${"ab".repeat(16)}"}""",
            ),
        )
        val config = EngineConfig.Singbox(
            KryoSerializer.serialize(bean), PersistedProtocol.LOCAL_PROXY.id, profileId = 7L,
        )
        assertNull(config.manualProfile(Upstream.None))
        assertIs<LocalProxyBean>(config.copy(proxyMode = true).manualProfile(Upstream.None))
    }
}
