package ru.ozero.desktop

import java.net.DatagramPacket
import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InstalledLinuxUrnetworkFixturePeerTest {
    @Test
    fun `fixture accepts UDP only from its configured peer and port`() {
        fun packet(address: String, port: Int) = DatagramPacket(
            byteArrayOf(1), 1, InetAddress.getByName(address), port,
        )
        assertTrue(InstalledLinuxUrnetworkPacketFixtureSmoke.acceptsPeerDatagram(packet("192.0.2.130", 19443)))
        assertFalse(InstalledLinuxUrnetworkPacketFixtureSmoke.acceptsPeerDatagram(packet("192.0.2.129", 19443)))
        assertFalse(InstalledLinuxUrnetworkPacketFixtureSmoke.acceptsPeerDatagram(packet("192.0.2.130", 19444)))
    }
}
