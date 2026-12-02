package ru.ozero.singboxsubscription.parser

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals

class ClashYamlParserAliasMatrixTest {
    @Test
    fun `reality public key aliases are read from root fields and nested reality options`() {
        val aliases = listOf(
            "pbk",
            "publicKey",
            "public-key",
            "public_key",
            "realityPublicKey",
            "reality_public_key",
        )

        aliases.forEach { alias ->
            val parsed = parseProxy(
                """
                proxies:
                  - name: $alias
                    type: vless
                    server: proxy.example.com
                    port: 443
                    uuid: profile-id
                    $alias: public-key-value
                """.trimIndent(),
            )

            assertEquals("public-key-value", parsed.realityPublicKey, "Root alias: $alias")
            assertEquals("reality", parsed.security, "Root alias should imply Reality: $alias")
        }

        aliases.forEach { alias ->
            val parsed = parseProxy(
                """
                proxies:
                  - name: nested-$alias
                    type: vless
                    server: proxy.example.com
                    port: 443
                    uuid: profile-id
                    reality-opts:
                      $alias: nested-public-key
                """.trimIndent(),
            )

            assertEquals("nested-public-key", parsed.realityPublicKey, "Nested alias: $alias")
            assertEquals("reality", parsed.security, "Nested alias should imply Reality: $alias")
        }
    }

    @Test
    fun `reality short id aliases accept root and nested spellings`() {
        val aliases = listOf("sid", "shortId", "short-id", "short_id", "realityShortId", "reality_short_id")

        aliases.forEach { alias ->
            val rootField = parseProxy(
                """
                proxies:
                  - name: $alias
                    type: vless
                    server: proxy.example.com
                    port: 443
                    uuid: profile-id
                    $alias: a1b2
                """.trimIndent(),
            )
            val nestedField = parseProxy(
                """
                proxies:
                  - name: nested-$alias
                    type: vless
                    server: proxy.example.com
                    port: 443
                    uuid: profile-id
                    reality_opts:
                      $alias: c3d4
                """.trimIndent(),
            )

            assertEquals("a1b2", rootField.realityShortId, "Root alias: $alias")
            assertEquals("c3d4", nestedField.realityShortId, "Nested alias: $alias")
        }
    }

    private fun parseProxy(yaml: String): VLESSBean =
        ClashYamlParser.parse(yaml).single() as VLESSBean
}
