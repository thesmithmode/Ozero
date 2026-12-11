package ru.ozero.singboxfmt

import com.esotericsoftware.kryo.Kryo
import com.esotericsoftware.kryo.KryoException
import com.esotericsoftware.kryo.io.ByteBufferOutput
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FormatBoundaryTest {
    private class MissingConstructor(val value: Int) : AbstractBean()

    @Test
    fun `canonical copies are isolated and failed copies report the same reason through both APIs`() {
        val source = VLESSBean().apply { type = " WebSocket " }
        val copy = assertIs<VLESSBean>(source.canonicalBeanOrThrow())
        assertNotSame(source, copy)
        assertEquals("ws", copy.type)
        assertEquals(" WebSocket ", source.type)

        val invalid = MissingConstructor(1)
        val rejection = assertIs<CanonicalizationResult.Rejected>(BeanCanonicalizer.canonicalize(invalid))
        val failure = assertFailsWith<IllegalArgumentException> { invalid.canonicalBeanOrThrow() }
        assertEquals("Bean canonicalization failed: ${rejection.reason}", failure.message)
    }

    @Test
    fun `well formed Kryo values outside the bean schema cannot be migrated`() {
        for (value in listOf(null, "plain string", 42)) {
            val bytes = ByteBufferOutput(128).use { output ->
                Kryo().writeClassAndObject(output, value)
                output.toBytes()
            }
            assertTrue(KryoSerializer.decodeCandidates(bytes).isEmpty())
            assertFailsWith<KryoException> { KryoSerializer.deserializeWithMigration(bytes) }
        }
    }

    @Test
    fun `standard links preserve explicit encryption and decode labels without a grpc service`() {
        for (flag in listOf("1", "TRUE", "Yes", "no", "0")) {
            val bean = VMessFmt.parse("vmess://id@edge.example?type=grpc&insecure=$flag&encryption=none#A+B")
            assertEquals(flag !in setOf("no", "0"), bean.allowInsecure)
            assertEquals("A B", bean.name)
            assertEquals("none", bean.encryption)
            assertEquals("", bean.grpcServiceName)
        }
        val ws = V2RayFmt.parseVLESS("vless://id@edge.example?type=ws&ed=2147483648#A+B")
        assertEquals(0, ws.maxEarlyData)
        assertEquals("A B", ws.name)
        assertEquals("A B", TrojanFmt.parse("trojan://pw@edge.example#A+B").name)
    }

    @Test
    fun `missing authority and malformed IPv6 port suffix never supply a port`() {
        val missing = UriCompat.parse("vmess://id@?type=ws")
        assertNull(missing.host)
        assertNull(missing.userInfo)
        assertEquals(-1, missing.port)
        val ipv6 = UriCompat.parse("vmess://id@[2001:db8::1]443")
        assertEquals("2001:db8::1", ipv6.host)
        assertEquals(-1, ipv6.port)
    }

    @Test
    fun `hyphenated plugin options take precedence when the server omits its port`() {
        val bean = ShadowsocksFmt.parse("ss://YWVzLTEyOC1nY206cHc@edge.example?plugin-opts=first&plugin_opts=other")
        assertEquals("first", bean.pluginOpts)
        assertEquals(1080, bean.serverPort)
        assertEquals("pw", bean.password)
    }
}
