package ru.ozero.app.ui

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class MainViewModelCancellationRethrowTest {

    private val resolverSource by lazy {
        source("src/main/java/ru/ozero/app/ui/ExitNodeResolver.kt")
    }

    @Test
    fun `Result toState rethrows CancellationException`() {
        val body = resolverSource
            .substringAfter("private fun Result<IpInfo>.toState")
            .substringBeforeLast("}")
        assertTrue(
            body.contains("if (it is kotlinx.coroutines.CancellationException) throw it") ||
                body.contains("if (it is CancellationException) throw it"),
            "Result.toState() must rethrow CancellationException instead of converting cancellation to Error.",
        )
    }

    private fun source(path: String): String {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val file = File(moduleRoot, path)
        assertTrue(file.exists(), "source not found: $file")
        return file.readText()
    }
}
