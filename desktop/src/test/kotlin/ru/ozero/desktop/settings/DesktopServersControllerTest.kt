package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopServersControllerTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `corrupt data is neither presented as empty nor overwritten`() = runBlocking {
        val file = directory.resolve("servers.json")
        val damaged = "{invalid"
        Files.writeString(file, damaged)
        DesktopPrivateFiles.secureOwnedFile(file)
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val controller = DesktopServersController(DesktopServersStore(file), dispatcher)
            assertNull(controller.load())
            assertNull(controller.update("a", "b", clear = false))
            assertNull(controller.update("a", "b", clear = true))
            assertEquals(damaged, Files.readString(file))
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun `missing file remains a real empty list`() = runBlocking {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val controller =
                DesktopServersController(DesktopServersStore(directory.resolve("missing.json")), dispatcher)
            assertEquals(emptyList<DesktopServer>(), controller.load())
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun `reads and writes are dispatched off the caller`() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatches = AtomicInteger()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatches.incrementAndGet()
                executor.execute(block)
            }
        }
        try {
            val controller =
                DesktopServersController(DesktopServersStore(directory.resolve("missing.json")), dispatcher)
            assertEquals(emptyList<DesktopServer>(), controller.load())
            assertEquals(emptyList<DesktopServer>(), controller.update("a", "b", clear = false))
            assertTrue(dispatches.get() >= 2)
        } finally {
            executor.shutdownNow()
        }
    }
}
