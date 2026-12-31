package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class PolicyTunFakeProcessTest : SingboxPolicyTunRunnerTestFixture() {
    @Test
    fun `normal stop reports stopped and signals exit`() {
        val process = FakeProcess(mutableListOf())
        process.start("{}", Path.of("/private"))
        val exit = process.exitSignal().toCompletableFuture()

        process.stop()

        assertTrue(exit.isDone)
        assertEquals(PolicyTunProcess.State.Stopped, process.state())
    }

    @Test
    fun `unexpected exit reports failure and signals exit`() {
        val process = FakeProcess(mutableListOf())
        process.start("{}", Path.of("/private"))
        val exit = process.exitSignal().toCompletableFuture()

        process.exit.complete(9)

        assertTrue(exit.isDone)
        assertTrue(process.state() is PolicyTunProcess.State.Failed)

        process.stop()

        assertEquals(PolicyTunProcess.State.Stopped, process.state())
        assertTrue(exit.isDone)
    }
}
