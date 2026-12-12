package ru.ozero.enginewarp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.commoncrypto.AtRestCipher
import ru.ozero.commoncrypto.AtRestSecrets
import ru.ozero.commoncrypto.PreferenceAtRest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WarpSlotSecretsCoverageMatrixTest {

    @BeforeEach
    fun installCipher() {
        installDefaultAtRestCipher()
    }

    @Test
    fun `a failed seal aborts the entire slot batch and retry encrypts all fields`() {
        val original = AtRestSecrets.cipher()
        val slots = """[{"rawIni":"first","config":{"priv":"second"}},{"config":{"priv":"third"}}]"""
        for (failAt in 1..3) {
            var attempts = 0
            try {
                AtRestSecrets.installCipher(object : AtRestCipher by original {
                    override fun encrypt(plaintext: ByteArray): ByteArray {
                        if (++attempts == failAt) error("unavailable")
                        return original.encrypt(plaintext)
                    }
                })
                assertNull(sealWarpSlotSecrets(slots))
                assertEquals(failAt, attempts)
            } finally {
                AtRestSecrets.installCipher(original)
            }
        }

        val sealed = checkNotNull(sealWarpSlotSecrets(slots))
        val batch = JSONArray(sealed)
        assertEquals("first", PreferenceAtRest.open(batch.getJSONObject(0).getString("rawIni")))
        assertEquals("second", PreferenceAtRest.open(batch.getJSONObject(0).getJSONObject("config").getString("priv")))
        assertEquals("third", PreferenceAtRest.open(batch.getJSONObject(1).getJSONObject("config").getString("priv")))
        assertNull(sealWarpSlotSecrets(sealed))
    }

    @Test
    fun `malformed and non-array JSON are rejected without throwing`() {
        assertNull(sealWarpSlotSecrets("not-json"))
        assertNull(sealWarpSlotSecrets("{}"))
    }

    @Test
    fun `array with primitive and slot without secrets stays unchanged`() {
        val original = JSONArray()
            .put("ignored")
            .put(JSONObject().put("id", "slot-without-secrets").put("config", JSONObject()))
            .toString()

        assertNull(sealWarpSlotSecrets(original))
    }

    @Test
    fun `plaintext raw ini and private key are sealed while unrelated fields survive`() {
        val rawIni = "[Interface]\nPrivateKey = raw-secret\n"
        val input = JSONArray()
            .put(
                JSONObject()
                    .put("id", "slot-1")
                    .put("rawIni", rawIni)
                    .put("label", "keep me")
                    .put("config", JSONObject().put("priv", "config-secret").put("pub", "public")),
            )
            .toString()

        val output = sealWarpSlotSecrets(input)

        val sealedJson = requireNotNull(output)
        val slot = JSONArray(sealedJson).getJSONObject(0)
        val sealedIni = slot.getString("rawIni")
        val config = slot.getJSONObject("config")
        val sealedPrivateKey = config.getString("priv")
        assertTrue(PreferenceAtRest.isSealed(sealedIni))
        assertTrue(PreferenceAtRest.isSealed(sealedPrivateKey))
        assertEquals(rawIni, PreferenceAtRest.open(sealedIni))
        assertEquals("config-secret", PreferenceAtRest.open(sealedPrivateKey))
        assertEquals("public", config.getString("pub"))
        assertEquals("keep me", slot.getString("label"))
        assertFalse(sealedJson.contains("raw-secret"))
        assertFalse(sealedJson.contains("config-secret"))
    }

    @Test
    fun `sealed empty null and absent fields do not trigger a rewrite`() {
        val sealed = PreferenceAtRest.seal("already-sealed")
        val original = JSONArray()
            .put(
                JSONObject()
                    .put("id", "slot-1")
                    .put("rawIni", sealed)
                    .put("config", JSONObject().put("priv", sealed).put("pub", "pub")),
            )
            .put(JSONObject().put("rawIni", "").put("config", JSONObject().put("priv", "")))
            .put(JSONObject().put("rawIni", JSONObject.NULL).put("config", JSONObject().put("priv", JSONObject.NULL)))
            .put(JSONObject().put("config", "invalid nested type"))
            .toString()

        assertNull(sealWarpSlotSecrets(original))
    }

    @Test
    fun `plaintext raw ini is sealed when the nested config is absent or malformed`() {
        val input = JSONArray()
            .put(JSONObject().put("rawIni", "[Interface]\nPrivateKey = one\n"))
            .put(JSONObject().put("rawIni", "[Interface]\nPrivateKey = two\n").put("config", "bad"))
            .toString()

        val output = sealWarpSlotSecrets(input)

        val result = JSONArray(requireNotNull(output))
        assertEquals(2, result.length())
        assertTrue(PreferenceAtRest.isSealed(result.getJSONObject(0).getString("rawIni")))
        assertTrue(PreferenceAtRest.isSealed(result.getJSONObject(1).getString("rawIni")))
    }
}
