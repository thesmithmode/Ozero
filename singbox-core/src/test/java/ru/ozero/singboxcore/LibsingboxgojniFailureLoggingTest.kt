package ru.ozero.singboxcore

import java.lang.reflect.Field
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LibsingboxgojniFailureLoggingTest {
    private var previousLogger: PersistentLogger? = null

    @BeforeEach
    fun resetLoader() {
        previousLogger = PersistentLoggers.instance
        field("loadAttempted").setBoolean(Libsingboxgojni, false)
        field("libraryLoaded").setBoolean(Libsingboxgojni, false)
        field("loadError").set(Libsingboxgojni, null)
    }

    @AfterEach
    fun restoreLoader() {
        PersistentLoggers.instance = previousLogger
        field("loadAttempted").setBoolean(Libsingboxgojni, false)
        field("libraryLoaded").setBoolean(Libsingboxgojni, false)
        field("loadError").set(Libsingboxgojni, null)
    }

    @Test
    fun `unsatisfied link error emits begin and failure records with the original error`() {
        val infoMessages = mutableListOf<String>()
        val errors = mutableListOf<Triple<String, String, Throwable?>>()
        PersistentLoggers.instance = recordingLogger(
            onInfo = { tag, message ->
                assertEquals("LibboxLoader", tag)
                infoMessages += message
            },
            onError = { tag, message, cause -> errors += Triple(tag, message, cause) },
        )

        Libsingboxgojni.loadOnce()

        assertEquals(1, infoMessages.size)
        assertTrue(infoMessages.single().startsWith("loadLibrary begin device="))
        assertTrue(infoMessages.single().contains(" sdk="))
        assertEquals(1, errors.size)
        val (tag, message, cause) = errors.single()
        assertEquals("LibboxLoader", tag)
        assertTrue(message.startsWith("libbox load FAILED dt="))
        assertTrue(message.contains(Libsingboxgojni.loadError.orEmpty()))
        assertTrue(message.contains("box", ignoreCase = true))
        assertIs<UnsatisfiedLinkError>(assertNotNull(cause))
        assertFalse(Libsingboxgojni.libraryLoaded)
        assertTrue(field("loadAttempted").getBoolean(Libsingboxgojni))
    }

    private fun recordingLogger(
        onInfo: (String, String) -> Unit,
        onError: (String, String, Throwable?) -> Unit,
    ): PersistentLogger = object : PersistentLogger {
        override fun trace(tag: String, msg: String) = Unit
        override fun debug(tag: String, msg: String) = Unit
        override fun info(tag: String, msg: String) = onInfo(tag, msg)
        override fun warn(tag: String, msg: String, t: Throwable?) = Unit
        override fun error(tag: String, msg: String, t: Throwable?) = onError(tag, msg, t)
    }

    private fun field(name: String): Field =
        Libsingboxgojni::class.java.getDeclaredField(name).apply { isAccessible = true }
}
