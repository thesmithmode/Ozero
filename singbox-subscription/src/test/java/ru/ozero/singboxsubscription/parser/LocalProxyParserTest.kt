package ru.ozero.singboxsubscription.parser

import org.junit.jupiter.api.Test
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxsubscription.RawUpdater
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalProxyParserTest {
    @Test
    fun `local proxy profiles are manual only`() {
        val entry = """192.0.2.1    {"ipAddress":"192.0.2.1"}""".toByteArray()
            .joinToString("") { "%02x".format(it) }
        for (json in listOf(
            """{"type":"tor","port":9050}""",
            """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor","TargetServerEntry":"$entry"}""",
        )) {
            val bean = assertIs<LocalProxyBean>(RawShareLinksParser.parse(json).single())
            val protocol = RawUpdater.protocolTypeOf(bean)
            assertEquals(PersistedProtocol.LOCAL_PROXY.id, protocol)
            assertIs<RecoveryResult.Success>(PersistedProfileRecovery.recover(KryoSerializer.serialize(bean), protocol))
            assertTrue(RawShareLinksParser.parseSubscription(json).isEmpty())
            assertTrue(Base64BundleParser.parse(java.util.Base64.getEncoder().encodeToString(json.toByteArray())).isEmpty())
        }
        val mixed = """{"type":"tor","port":9050,"outbounds":[{"type":"trojan","server":"example.org","server_port":443,"password":"x"}]}"""
        assertTrue(RawShareLinksParser.parseSubscription(mixed).isEmpty())
        val invalid = """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor","TargetServerEntry":"entry"}"""
        assertTrue(RawShareLinksParser.parse(invalid).isEmpty())
    }
}
