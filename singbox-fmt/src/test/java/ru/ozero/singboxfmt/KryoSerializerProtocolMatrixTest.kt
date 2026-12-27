package ru.ozero.singboxfmt

import com.esotericsoftware.kryo.KryoException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class KryoSerializerProtocolMatrixTest {
    @Test
    fun `versioned serialization and pool copy retain every persisted protocol`() {
        val beans = listOf(
            VLESSBean().apply { uuid = "vless-id" },
            VMessBean().apply { uuid = "vmess-id" },
            TrojanBean().apply { password = "trojan-password" },
            ShadowsocksBean().apply {
                method = "chacha20-ietf-poly1305"
                password = "ss-password"
            },
        )

        beans.forEachIndexed { protocol, bean ->
            val bytes = KryoSerializer.serialize(bean)
            val decoded = KryoSerializer.deserializeWithMigration(bytes)
            val copied = KryoSerializer.copy(bean)

            assertEquals(protocol, bytes[5].toInt())
            assertEquals(bean.javaClass, decoded.bean.javaClass)
            assertEquals(bean.javaClass, copied.javaClass)
            assertEquals(null, decoded.migratedBlob)
            assertEquals(BeanBlobSchema.VERSIONED_V1, KryoSerializer.decodeCandidates(bytes).single().schema)
        }
    }

    @Test
    fun `modern profiles preserve credentials and protocol specific fields in portable and persisted formats`() {
        val beans = listOf(
            Hysteria2Bean().apply {
                password = "hy-password"
                serverPorts = "443,2000-3000"
                obfs = "salamander"
                obfsPassword = "obfs-password"
            },
            TuicBean().apply {
                uuid = "12345678-1234-1234-1234-123456789abc"
                password = "tuic-password"
                udpOverStream = true
                heartbeat = "5s"
            },
            AnyTlsBean().apply {
                password = "any-password"
                idleSessionTimeout = "1m"
                minIdleSession = 2
            },
        )
        beans.forEachIndexed { index, bean ->
            bean.sni = "example.org"
            bean.alpn = "h2"
            val bytes = KryoSerializer.serialize(bean)
            assertEquals(index + 4, bytes[5].toInt())
            val decoded = KryoSerializer.deserializeWithMigration(bytes).bean
            val portable = PortableProfileJson.decode(PortableProfileJson.encode(bean))
            val copy = KryoSerializer.copy(bean)
            for (result in listOf(decoded, portable, copy)) {
                assertEquals(PortableProfileJson.encode(bean).toString(), PortableProfileJson.encode(result).toString())
            }
            assertEquals(BeanBlobSchema.VERSIONED_V1, KryoSerializer.decodeCandidates(bytes).single().schema)
        }
    }

    @Test
    fun `empty or header-only blobs fail with a stable unsupported blob error`() {
        val headerOnly = byteArrayOf(0x4e, 0x42, 0x5a, 0x4f, 1, 0)
        listOf(byteArrayOf(), headerOnly).forEach(::assertUnsupported)
    }

    @Test
    fun `versioned payload rejects unknown versions mismatched protocols and trailing bytes`() {
        val bytes = KryoSerializer.serialize(TrojanBean().apply { password = "secret" })

        assertUnsupported(bytes.copyOf().apply { this[4] = 2 })
        assertUnsupported(bytes.copyOf().apply { this[5] = 1 })
        assertUnsupported(bytes + byteArrayOf(0))
    }

    private fun assertUnsupported(bytes: ByteArray) {
        assertEquals(emptyList<DecodedCandidate>(), KryoSerializer.decodeCandidates(bytes))
        val failure = assertThrows(KryoException::class.java) { KryoSerializer.deserializeWithMigration(bytes) }
        assertEquals("Unsupported bean blob", failure.message)
    }
}
