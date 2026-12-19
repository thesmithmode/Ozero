package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.InetAddress

class WindowsPhysicalAdapterTest {
    @Test
    fun `physical adapter verification stops at first failure and requires an exact local address`() {
        val candidate = WindowsEgressGuard.UnderlayFlow(3, "192.168.10.20", 50000, "149.154.175.50", 443)
        val local = InetAddress.getByName(candidate.localAddress)
        val other = InetAddress.getByName("192.168.10.21")
        val steps = listOf("down", "loopback", "virtual", "no hardware address", "wrong address")
        for (failure in steps + "valid") {
            val inspected = mutableListOf<String>()
            fun fails(step: String): Boolean {
                inspected += step
                return failure == step
            }
            fun verify() = candidate.requirePhysicalAdapter(
                local,
                up = !fails("down"),
                loopback = { fails("loopback") },
                virtual = { fails("virtual") },
                hardwareAddress = { if (fails("no hardware address")) null else byteArrayOf(1, 2, 3, 4, 5, 6) },
                addresses = { if (fails("wrong address")) sequenceOf(other) else sequenceOf(other, local) },
            )
            if (failure == "valid") {
                verify()
                assertEquals(steps, inspected)
            } else {
                assertThrows(IllegalArgumentException::class.java) { verify() }
                assertEquals(steps.takeWhile { it != failure } + failure, inspected)
            }
        }
    }
}
