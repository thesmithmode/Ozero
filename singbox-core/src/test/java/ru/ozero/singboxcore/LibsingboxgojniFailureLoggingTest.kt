package ru.ozero.singboxcore

import java.io.File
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
import kotlin.test.assertSame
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

    @Test
    fun successfulNativeLoadUpdatesStateWithAndWithoutLogging() {
        val directory = if (File.separatorChar == '/') "lib" else "bin"
        val library = File(System.getProperty("java.home"), "$directory/${System.mapLibraryName("javajpeg")}")
        val loader = BoxLoader { library.absolutePath }
        val messages = mutableListOf<String>()
        PersistentLoggers.instance = recordingLogger(
            onInfo = { _, message -> messages += message },
            onError = { _, message, cause -> throw AssertionError(message, cause) },
        )

        loader.loadTwice()
        assertTrue(loader.loaded, loader.error)
        assertEquals(null, loader.error)
        assertTrue(messages.first().startsWith("loadLibrary begin"))
        assertTrue(messages.last().startsWith("libbox loaded OK dt="))
        assertEquals(2, messages.size)

        PersistentLoggers.instance = null
        loader.resetSuccess()
        loader.loadTwice()
        assertTrue(loader.loaded, loader.error)
        assertEquals(null, loader.error)
    }

    @Test
    fun nativeFailuresKeepCauseAndUseTypeWhenMessageIsAbsent() {
        listOf(
            UnsatisfiedLinkError() to "libbox load FAILED",
            SecurityException("blocked") to "libbox load denied",
            SecurityException() to "libbox load denied",
            IllegalStateException("unexpected") to "libbox load error",
            IllegalStateException() to "libbox load error",
        ).forEach { (failure, prefix) ->
            val errors = mutableListOf<Pair<String, Throwable?>>()
            val logger = recordingLogger(
                onInfo = { _, _ -> },
                onError = { _, message, cause -> errors += message to cause },
            )
            val expected = failure.message ?: failure.javaClass.simpleName
            for (sink in listOf(null, logger)) {
                PersistentLoggers.instance = sink
                val loader = BoxLoader { throw failure }
                loader.loadTwice()
                assertFalse(loader.loaded)
                assertEquals(expected, loader.error)
                assertEquals(if (sink == null) 0 else 1, errors.size)
            }
            val (message, cause) = errors.single()
            assertTrue(message.startsWith(prefix))
            assertTrue(message.endsWith(": $expected"))
            assertSame(failure, cause)
        }
    }

    private class BoxLoader(private val resolve: () -> String) :
        ClassLoader(Libsingboxgojni::class.java.classLoader) {
        private val requests = mutableListOf<String>()
        private val type = Libsingboxgojni::class.java.let { original ->
            val bytes = checkNotNull(original.getResourceAsStream("Libsingboxgojni.class")).use { it.readBytes() }
            defineClass(original.name, bytes, 0, bytes.size)
        }
        private val instance = type.getField("INSTANCE").get(null)
        val loaded get() = type.getMethod("getLibraryLoaded").invoke(instance) as Boolean
        val error get() = type.getMethod("getLoadError").invoke(instance) as String?

        override fun findLibrary(libname: String): String {
            requests += libname
            return resolve()
        }

        fun loadTwice() {
            repeat(2) { type.getMethod("loadOnce").invoke(instance) }
            assertEquals(listOf("box"), requests)
        }

        fun resetSuccess() {
            requests.clear()
            for (name in listOf("loadAttempted", "libraryLoaded")) {
                type.getDeclaredField(name).apply {
                    isAccessible = true
                    setBoolean(null, false)
                }
            }
        }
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
