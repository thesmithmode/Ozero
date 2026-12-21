package ru.ozero.desktop

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

internal class BrokerSmokeChecksTest {
    @Test
    fun `unknown leases cannot launch and installed sessions must use exactly one matching command`() {
        val helper = Path.of("/usr/libexec/ozero/ozero-net-helper")
        val command = listOf("/usr/libexec/ozero/ozero-auth-agent")
        val commands = listOf(command)
        BrokerSmokeChecks.verifyNoLaunch(0, emptyList())
        BrokerSmokeChecks.verifySingleLaunch(1, commands, helper)
        assertThrows(IllegalStateException::class.java) { BrokerSmokeChecks.verifyNoLaunch(1, emptyList()) }
        assertThrows(IllegalStateException::class.java) { BrokerSmokeChecks.verifyNoLaunch(0, commands) }
        for (count in listOf(0, 2)) {
            assertThrows(IllegalStateException::class.java) {
                BrokerSmokeChecks.verifySingleLaunch(count, commands, helper)
            }
        }
        for (bad in listOf(
            emptyList(),
            commands + commands,
            listOf(command + "extra"),
            listOf(command.drop(1)),
            listOf(listOf("/usr/bin/pkexec", helper.toString(), "session")),
        )) {
            assertThrows(IllegalStateException::class.java) { BrokerSmokeChecks.verifySingleLaunch(1, bad, helper) }
        }
        assertThrows(IllegalStateException::class.java) {
            BrokerSmokeChecks.verifySingleLaunch(1, commands, Path.of("/opt/ozero/helper"))
        }
    }

    @Test
    fun `cancellation requires both failure flags and a confirmed process exit`() {
        val cancelled = LinuxHelperBrokerException("cancelled", helperDidNotRun = true)
        val exited = BrokerProcess(true)
        BrokerSmokeChecks.verifyCancellation(cancelled, exited)
        for (failure in listOf(
            null,
            IllegalStateException(),
            LinuxHelperBrokerException("created", discardBroker = true),
            LinuxHelperBrokerException("retained", helperDidNotRun = true, discardBroker = false),
        )) {
            assertThrows(IllegalStateException::class.java) { BrokerSmokeChecks.verifyCancellation(failure, exited) }
        }
        for (process in listOf(null, BrokerProcess(false))) {
            assertThrows(IllegalStateException::class.java) { BrokerSmokeChecks.verifyCancellation(cancelled, process) }
        }
    }

    private class BrokerProcess(private val exited: Boolean) : Process() {
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(2_000, unit.toMillis(timeout))
            return exited
        }
        override fun getOutputStream() = error("unexpected write")
        override fun getInputStream() = error("unexpected read")
        override fun getErrorStream() = error("unexpected read")
        override fun waitFor() = error("unbounded wait")
        override fun exitValue() = error("unexpected exit code request")
        override fun destroy() = error("unexpected process signal")
    }
}
