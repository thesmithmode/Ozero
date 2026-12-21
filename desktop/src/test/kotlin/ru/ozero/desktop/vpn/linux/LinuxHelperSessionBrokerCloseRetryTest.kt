package ru.ozero.desktop.vpn.linux

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerCloseRetryTest {
    @Test
    fun `failed cleanup remains observable on subsequent close`() {
        val process = FakeBrokerProcess(shutdownExitCode = 1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        client.start(java.util.UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
        assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
        assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
    }
}
