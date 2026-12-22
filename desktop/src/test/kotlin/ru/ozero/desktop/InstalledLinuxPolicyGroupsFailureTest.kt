package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class InstalledLinuxPolicyGroupsFailureTest {
    private class Traffic(private val fault: String) : InstalledLinuxPolicyGroupsSmoke.GroupTraffic {
        override fun route(address: String, device: String) {
            check(fault != "route" || address != "1.1.1.1")
        }

        override fun query(host: String): String = when (host) {
            "direct.ozero.test" -> if (fault == "direct-dns") "198.18.0.1" else "203.0.113.9"
            else -> if (fault == "fake-dns") "203.0.113.8" else "198.18.0.1"
        }

        override fun request(address: String, host: String): String = when {
            host == "direct.ozero.test" -> "policy-direct"
            fault == "leak" -> "escaped"
            else -> throw IOException("blocked")
        }
    }

    @Test
    fun `incorrect routes DNS and blocked traffic all fail the smoke`() {
        for (fault in listOf("route", "direct-dns", "fake-dns", "leak")) {
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyGroupsSmoke.verifyGroups(Traffic(fault), blockFirst = true)
            }
        }
    }
}
