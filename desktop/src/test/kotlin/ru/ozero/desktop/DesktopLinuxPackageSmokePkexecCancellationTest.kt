package ru.ozero.desktop

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.currentLinuxUid

class DesktopLinuxPackageSmokePkexecCancellationTest {
    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    fun `pkexec command cancellation is tested without privileged installation`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val pkexecPath = Path.of("/test/installed/pkexec")
        val helperPath = Path.of("/test/installed/ozero-net-helper")
        val uid = currentLinuxUid()

        DesktopLinuxPackageSmoke.verifyPkexecCommandCancellationWithClientFactory(
            pkexecPath = pkexecPath,
            helperPath = helperPath,
            uid = uid,
            clientFactory = { suppliedPkexec, suppliedHelper, commands, process, brokerLaunched ->
                LinuxHelperSessionBrokerClient(
                    launchBroker = {
                        commands += listOf(suppliedPkexec.toString(), suppliedHelper.toString(), "session")
                        ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start().also {
                            process.set(it)
                            brokerLaunched.countDown()
                        }
                    },
                    expectedUid = { uid },
                    authorizationTimeoutMillis = 10_000,
                    startupTimeoutMillis = 10_000,
                    defaultRequestTimeoutMillis = 1_000,
                    shutdownTimeoutMillis = 1_000,
                )
            },
        )
    }
}
