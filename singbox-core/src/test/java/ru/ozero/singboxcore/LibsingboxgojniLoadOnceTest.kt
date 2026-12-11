package ru.ozero.singboxcore

import java.lang.reflect.Field
import ru.ozero.enginescore.PersistentLoggers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LibsingboxgojniLoadOnceTest {

    @BeforeEach
    fun resetBeforeTest() = resetLoaderState()

    @AfterEach
    fun resetAfterTest() = resetLoaderState()

    private fun resetLoaderState() {
        field("loadAttempted").setBoolean(Libsingboxgojni, false)
        field("libraryLoaded").setBoolean(Libsingboxgojni, false)
        field("loadError").set(Libsingboxgojni, null)
    }

    @Test
    fun `missing native library failure is remembered and a second load attempt is a no op`() {
        Libsingboxgojni.loadOnce()

        val firstError = Libsingboxgojni.loadError
        assertFalse(Libsingboxgojni.libraryLoaded)
        assertNotNull(firstError)
        assertTrue(firstError.contains("box", ignoreCase = true))
        assertTrue(field("loadAttempted").getBoolean(Libsingboxgojni))

        field("loadError").set(Libsingboxgojni, "sentinel-after-first-attempt")
        Libsingboxgojni.loadOnce()

        assertEquals("sentinel-after-first-attempt", Libsingboxgojni.loadError)
        assertFalse(Libsingboxgojni.libraryLoaded)
    }

    @Test
    fun `missing logger does not prevent failure state from being recorded`() {
        val previousLogger = PersistentLoggers.instance
        PersistentLoggers.instance = null
        try {
            Libsingboxgojni.loadOnce()

            assertFalse(Libsingboxgojni.libraryLoaded)
            assertNotNull(Libsingboxgojni.loadError)
            assertTrue(field("loadAttempted").getBoolean(Libsingboxgojni))
        } finally {
            PersistentLoggers.instance = previousLogger
        }
    }

    private fun field(name: String): Field =
        Libsingboxgojni::class.java.getDeclaredField(name).apply { isAccessible = true }
}
