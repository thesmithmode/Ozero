package ru.ozero.enginesingbox

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import kotlin.test.assertFailsWith

class SingboxSocketProtectorTest {
    @Test
    fun `closes the socket descriptor when protection throws`() {
        val socket = mockk<ParcelFileDescriptor>(relaxed = true)
        every { socket.fd } returns 42
        val protector = VpnSocketProtector { throw IllegalStateException("protection failed") }
        VpnSocketProtectorHolder.bind(protector)
        try {
            assertFailsWith<IllegalStateException> { SingboxSocketProtector().protect(socket) }
            verify(exactly = 1) { socket.close() }
        } finally {
            VpnSocketProtectorHolder.unbind(protector)
        }
    }
}
