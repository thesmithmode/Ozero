package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSmokeCleanupMatrixTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun packageCleanupAlwaysAttemptsDeletionAndPreservesFailureOrder() {
        for (mask in 0..7) {
            val exerciseFails = mask and 1 != 0
            val closeFails = mask and 2 != 0
            val deleteFails = mask and 4 != 0
            val events = mutableListOf<String>()
            val primary = IllegalArgumentException("exercise")
            val close = IllegalStateException("close")
            val thrown = runCatching {
                runBlocking {
                    DesktopLinuxPackageSmoke.withPackageCleanup(
                        closeRuntime = {
                            events += "close"
                            if (closeFails) throw close
                        },
                        deleteDirectory = {
                            events += "delete"
                            !deleteFails
                        },
                    ) {
                        events += "exercise"
                        if (exerciseFails) throw primary
                    }
                }
            }.exceptionOrNull()
            assertEquals(listOf("exercise", "close", "delete"), events)
            when {
                exerciseFails -> {
                    assertSame(primary, thrown)
                    val suppressed = (if (closeFails) 1 else 0) + (if (deleteFails) 1 else 0)
                    assertEquals(suppressed, primary.suppressed.size)
                }
                closeFails -> {
                    assertSame(close, thrown)
                    assertEquals(if (deleteFails) 1 else 0, close.suppressed.size)
                }
                deleteFails -> assertTrue(thrown is IllegalStateException)
                else -> assertNull(thrown)
            }
        }
    }

    @Test
    fun policyCleanupRequiresSuccessfulDisconnectAndStoppedState() {
        for (disconnected in listOf(false, true)) {
            for (stopped in listOf(false, true)) {
                val calls = mutableListOf<String>()
                val result = runCatching {
                    InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                        disconnect = {
                            calls += "disconnect"
                            disconnected
                        },
                        stopped = {
                            calls += "state"
                            stopped
                        },
                    ) { calls += "exercise" }
                }
                assertEquals(disconnected && stopped, result.isSuccess)
                assertEquals(
                    if (disconnected) listOf("exercise", "disconnect", "state") else listOf("exercise", "disconnect"),
                    calls,
                )
            }
        }
    }

    @Test
    fun policyFailureStillDisconnectsAndRetainsOriginalFailure() {
        val primary = IllegalArgumentException("traffic")
        var attempted = false
        val failure = assertThrows(IllegalArgumentException::class.java) {
            InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                disconnect = {
                    attempted = true
                    false
                },
                stopped = { error("State must not be checked after failed disconnect") },
            ) { throw primary }
        }
        assertTrue(attempted)
        assertSame(primary, failure)
        assertEquals(1, failure.suppressed.size)
    }

    @Test
    fun firstLaunchRemovesOnlyItsTemporaryProfileAfterFailure() {
        val profile = Files.createDirectory(root.resolve("profile"))
        Files.writeString(Files.createDirectory(profile.resolve("nested")).resolve("config"), "temporary")
        val neighbor = Files.writeString(root.resolve("neighbor"), "keep")
        val primary = IllegalStateException("check failed")
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopLinuxFirstLaunchSmoke.withTemporaryProfile(profile) { throw primary }
        }
        assertSame(primary, failure)
        assertFalse(Files.exists(profile))
        assertEquals("keep", Files.readString(neighbor))
    }
}
