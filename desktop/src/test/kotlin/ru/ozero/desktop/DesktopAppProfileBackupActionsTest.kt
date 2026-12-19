package ru.ozero.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopAppProfileBackupActionsTest {
    @Test
    fun `password is wiped when scope is already cancelled before IO dispatch`() {
        val password = "secret".toCharArray()
        val scope = CoroutineScope(Job().also { it.cancel() })

        runBlocking {
            scope.launchWithPassword(password) { error("cancelled scope ran") }.join()
        }

        assertTrue(password.all { it == '\u0000' })
    }
}
