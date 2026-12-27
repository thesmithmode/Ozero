package ru.ozero.singboxconfig

import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.LocalProxyBean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalProxyTest {
    @Test
    fun `manual profiles round trip and reject invalid input`() {
        val tor = assertNotNull(LocalProxyBean.fromJson("""{"type":"tor","port":9050}"""))
        assertEquals(9050, tor.serverPort)
        assertEquals("tor", LocalProxyBean.fromJson(tor.toJson())?.protocol)
        assertNull(LocalProxyBean.fromJson("""{"type":"tor","host":"example.org","port":9050}"""))
        assertNull(LocalProxyBean.fromJson("""{"type":"tor","port":0}"""))
        val entry = """192.0.2.1    {"ipAddress":"192.0.2.1"}""".toByteArray()
            .joinToString("") { "%02x".format(it) }
        val psiphon = assertNotNull(
            LocalProxyBean.fromJson(
                """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor",""" +
                    """"TargetServerEntry":"$entry","EgressRegion":"US"}""",
            ),
        )
        assertEquals(
            entry,
            (KryoSerializer.deserialize<LocalProxyBean>(KryoSerializer.serialize(psiphon))).targetServerEntry,
        )
        assertEquals("US", LocalProxyBean.fromJson(psiphon.toJson())?.egressRegion)
        assertNull(LocalProxyBean.fromJson("""{"type":"psiphon","SponsorId":"sponsor"}"""))
    }

    @Test
    fun `psiphon import enforces encoded entry boundaries and characters`() {
        fun profile(entry: String) =
            """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor",""" +
                """"TargetServerEntry":"$entry"}"""
        for (entry in listOf("aB".repeat(16), "0f".repeat(32768))) {
            assertNotNull(LocalProxyBean.fromJson(profile(entry)))
        }
        for (entry in listOf("", "ab".repeat(15), "a".repeat(33), "ab".repeat(32769), "g" + "0".repeat(31), "entry")) {
            assertNull(LocalProxyBean.fromJson(profile(entry)))
        }
    }

    @Test
    fun `bridge is loopback only with no direct outbound`() {
        val config = JSONObject(ConfigBuilder.buildLocalProxyConfig(10818, 9050))
        val inbound = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("127.0.0.1", inbound.getString("listen"))
        val outbounds = config.getJSONArray("outbounds")
        assertEquals(1, outbounds.length())
        assertEquals("127.0.0.1", outbounds.getJSONObject(0).getString("server"))
        assertEquals("socks", outbounds.getJSONObject(0).getString("type"))
        assertFalse(config.toString().contains("\"direct\""))
        assertTrue(config.getJSONObject("log").getBoolean("disabled"))
    }
}
