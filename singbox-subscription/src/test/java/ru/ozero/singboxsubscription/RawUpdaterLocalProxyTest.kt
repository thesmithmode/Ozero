package ru.ozero.singboxsubscription

import org.junit.jupiter.api.Test
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxsubscription.parser.RawShareLinksParser
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RawUpdaterLocalProxyTest {
    @Test
    fun `local proxy profiles use local proxy protocol`() {
        val entry = """192.0.2.1    {"ipAddress":"192.0.2.1"}""".toByteArray()
            .joinToString("") { "%02x".format(it) }
        for (json in listOf(
            """{"type":"tor","port":9050}""",
            """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor","TargetServerEntry":"$entry"}""",
        )) {
            val bean = assertIs<LocalProxyBean>(RawShareLinksParser.parse(json).single())
            assertEquals(PersistedProtocol.LOCAL_PROXY.id, RawUpdater.protocolTypeOf(bean))
        }
    }
}
