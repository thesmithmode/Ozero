package ru.ozero.desktop

import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WarpSmokeIdentityTest {
    @Test
    fun `each registration fixture gets a fresh WireGuard private identity`() {
        val keys = List(4) { freshWarpSmokePrivateKey() }
        assertEquals(keys.size, keys.toSet().size)
        for (key in keys) assertEquals(32, Base64.getDecoder().decode(key).size)
    }
}
