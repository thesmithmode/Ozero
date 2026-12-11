package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsNetworkServiceDiagnosticMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `health trace accepts only known fixed stages and keeps correlation fields`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val trace = temp.resolve("health-rpc.trace")
        val connectionId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val requestId = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val allowedStages = listOf(
            "caller-discovery-entered", "caller-discovery-complete", "caller-discovery-missing",
            "pipe-create-entered", "pipe-created", "client-connected", "client-process-identified",
            "blocking-mode-reset-entered", "blocking-mode-reset-complete", "authentication-entered",
            "authentication-complete", "frame-length-read-entered", "frame-read-entered",
            "health-request-decoded", "request-handler-entered", "request-handler-complete",
            "request-handler-failed", "response-write-entered", "response-written",
            "response-flush-entered", "response-flush-complete", "pipe-closed",
        )
        journal.beginHealthRpcTrace()

        allowedStages.forEach { stage ->
            journal.recordHealthRpcTrace(connectionId, 42, requestId, stage)
        }
        val contents = Files.readString(trace)
        assertEquals(allowedStages.size, contents.lineSequence().count { it.contains("stage=") })
        assertTrue(contents.contains("connection=$connectionId clientPid=42 requestId=$requestId"))
        assertTrue(allowedStages.all(contents::contains))
        assertThrows(IllegalArgumentException::class.java) {
            journal.recordHealthRpcTrace(connectionId, 42, requestId, "response-written token=secret")
        }
        assertThrows(IllegalArgumentException::class.java) {
            journal.recordHealthRpcTrace(connectionId, -1, requestId, "pipe-closed")
        }
        assertFalse(Files.readString(trace).contains("secret"))
    }

    @Test
    fun `diagnostic rendering redacts secret assignment variants and flattens control characters`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val failure = IllegalStateException(
            "token=tok password:pw credential=creds secret=s private_key=key " +
                "config:blob payload=data https://private.example/path C:\\Users\\alice\\secret\nnext\tline",
        )
        val rendered = journal.invokePrivate("renderFailure", "HEV_NATIVE", failure) as String

        listOf("=tok", "=pw", "=creds", "private.example", "alice", "=blob", "=data").forEach {
            assertFalse(rendered.contains(it), "diagnostic leaked $it")
        }
        assertTrue(rendered.contains("token=<redacted>"))
        assertTrue(rendered.contains("password=<redacted>"))
        assertTrue(rendered.contains("credential=<redacted>"))
        assertTrue(rendered.contains("private_key=<redacted>"))
        assertTrue(rendered.contains("<uri-redacted>"))
        assertTrue(rendered.contains("<path-redacted>"))
        assertFalse(rendered.contains('\t'))
        assertFalse(rendered.contains("\nnext"))
    }

    @Test
    fun `pipe open diagnostic parser accepts only anchored known result shapes`() {
        val client = WindowsNetworkBrokerClient()
        val cases = listOf(
            "wait-pipe-returned succeeded=true arbitrary=C:\\secret" to "broker-pipe-wait-succeeded",
            "wait-pipe-returned succeeded=false win32Error=0" to "broker-pipe-wait-failed-win32-0",
            "wait-pipe-returned succeeded=false win32Error=4294967295" to "broker-pipe-wait-failed-win32-unknown",
            "wait-pipe-returned succeeded=false win32Error=1 trailing" to "broker-pipe-wait-failed-win32-unknown",
            "wait-pipe-returned succeeded=maybe win32Error=5" to "broker-pipe-wait-result-unavailable",
            "prefix wait-pipe-returned succeeded=true " to "broker-pipe-open-stage-unclassified",
            "create-pipe-handle-returned succeeded=false win32Error=5" to "broker-pipe-handle-create-failed-win32-5",
            "service-identity-program-files-present=false" to "broker-program-files-missing",
            "service-identity-scm-matches=false details=C:\\private" to "broker-service-identity-rejected",
            "unrecognized token=secret" to "broker-pipe-open-stage-unclassified",
        )

        cases.forEach { (input, expected) ->
            assertEquals(expected, map(client, input), input)
        }
    }

    private fun map(client: WindowsNetworkBrokerClient, stage: String): String {
        val method = client.javaClass.declaredMethods.single { it.name == "safePipeOpenStage" }
        method.isAccessible = true
        return method.invoke(client, stage) as String
    }

    private fun Any.invokePrivate(name: String, vararg args: Any): Any? {
        val method = javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }
        method.isAccessible = true
        return try {
            method.invoke(this, *args)
        } catch (failure: java.lang.reflect.InvocationTargetException) {
            throw failure.targetException
        }
    }
}
