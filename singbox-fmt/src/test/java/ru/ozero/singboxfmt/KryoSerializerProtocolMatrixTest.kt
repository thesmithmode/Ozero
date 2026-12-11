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
            ShadowsocksBean().apply { method = "chacha20-ietf-poly1305"; password = "ss-password" },
        )

        beans.forEach { bean ->
            val bytes = KryoSerializer.serialize(bean)
            val decoded = KryoSerializer.deserializeWithMigration(bytes)
            val copied = KryoSerializer.copy(bean)

            assertEquals(bean.javaClass, decoded.bean.javaClass)
            assertEquals(bean.javaClass, copied.javaClass)
            assertEquals(null, decoded.migratedBlob)
            assertEquals(BeanBlobSchema.VERSIONED_V1, KryoSerializer.decodeCandidates(bytes).single().schema)
        }
    }

    @Test
    fun `empty or header-only blobs fail with a stable unsupported blob error`() {
        assertEquals(emptyList(), KryoSerializer.decodeCandidates(byteArrayOf()))
        assertThrows(KryoException::class.java) { KryoSerializer.deserializeWithMigration(byteArrayOf()) }

        val headerOnly = byteArrayOf(0x4e, 0x42, 0x5a, 0x4f, 1, 0)
        assertEquals(emptyList(), KryoSerializer.decodeCandidates(headerOnly))
        assertThrows(KryoException::class.java) { KryoSerializer.deserializeWithMigration(headerOnly) }
    }
}
