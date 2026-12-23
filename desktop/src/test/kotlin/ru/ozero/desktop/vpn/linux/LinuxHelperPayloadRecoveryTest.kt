package ru.ozero.desktop.vpn.linux

import java.util.UUID
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxHelperPayloadRecoveryTest {
    @Test
    fun `failed payload preparation releases the lease without launching the helper`() {
        val leaseId = UUID.randomUUID().toString()
        val failure = IllegalStateException("payload serialization failed")
        val payload = object : JSONObject() {
            override fun toString(): String = throw failure
        }
        val stopped = mutableListOf<String>()
        var launches = 0
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess()
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches++
                process
            },
            expectedUid = { 1000L },
            defaultRequestTimeoutMillis = 2_000,
            onLeaseStopped = { stopped += it },
        ).use { client ->
            val thrown = assertThrows(IllegalStateException::class.java) { client.start(leaseId, payload) }
            assertSame(failure, thrown)
            assertEquals(0, launches)
            assertEquals(listOf(leaseId), stopped)

            val lease = client.start(leaseId, JSONObject().put("mode", "hev"))
            assertEquals(1, launches)
            lease.close()
        }
    }

    @Test
    fun `failed cleanup preserves startup failure and permits a later stop retry`() {
        val leaseId = UUID.randomUUID().toString()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess(
            startError = "startup failed",
            stopFailureCount = 1,
        )
        val callbackFailure = IllegalStateException("owner callback failed")
        var cleanupLease: String? = null
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            defaultRequestTimeoutMillis = 2_000,
        ).use { client ->
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "hev"), onCleanupFailed = {
                    cleanupLease = it
                    throw callbackFailure
                })
            }
            assertEquals(leaseId, cleanupLease)
            assertEquals(2, failure.suppressed.size)
            assertSame(callbackFailure, failure.suppressed.last())
            client.stop(leaseId)
            assertEquals(3, process.requestCount.get())
        }
    }
}
