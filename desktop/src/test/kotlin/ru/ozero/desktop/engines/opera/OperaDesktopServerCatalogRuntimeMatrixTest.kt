package ru.ozero.desktop.engines.opera

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OperaDesktopServerCatalogRuntimeMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `malformed CSV rows do not discard quoted regions or valid boundary ports`() = runBlocking {
        val output = """
            country_code,country_name,host,ip_address,port
            AS,Asia
            AS,Asia,a.example,,443
            AS,Asia,a.example,not an address,443
            AS,Asia,a.example,192.0.2.1,0
            AS,Asia,a.example,192.0.2.1,65536
            AS,Asia,a.example,192.0.2.1,port
            AS,Asia,a.example,192.0.2.1,"443"
            AS,Asia,-bad.example,192.0.2.1,443
            AS,Asia,a.example,192.0.2.1,1
            AS,"Asia, ""East"" region",b.example,192.0.2.2,65535
        """.trimIndent()
        val binary = Files.createFile(temp.resolve("opera"))
        val catalog = OperaDesktopServerCatalog(binary.toFile(), temp.toFile()) {
            CompletedProcess(output.toByteArray())
        }
        assertEquals(
            listOf(
                OperaDesktopServer("AS", "Asia", "a.example", "192.0.2.1", 443),
                OperaDesktopServer("AS", "Asia", "a.example", "192.0.2.1", 1),
                OperaDesktopServer("AS", "Asia, \"East\" region", "b.example", "192.0.2.2", 65535),
            ),
            catalog.list(OperaDesktopRegion.AS),
        )
    }

    @Test
    fun `interruption during forced shutdown retries termination before deleting invocation directory`() {
        val binary = Files.createFile(temp.resolve("opera"))
        lateinit var scan: File
        var forcedStops = 0
        val process = object : CompletedProcess(byteArrayOf()) {
            override fun isAlive() = forcedStops < 2
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                if (unit == TimeUnit.MILLISECONDS) return false
                assertTrue(scan.isDirectory)
                throw InterruptedException()
            }
            override fun destroyForcibly(): Process {
                forcedStops++
                return this
            }
        }
        val catalog = OperaDesktopServerCatalog(binary.toFile(), temp.toFile()) {
            scan = it.directory()
            process
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { catalog.list(OperaDesktopRegion.EU) }
        }
        assertEquals("Opera server check timed out", failure.message)
        assertEquals(2, forcedStops)
        assertFalse(scan.exists())
    }

    @Test
    fun `catalog passes isolated listing command and parses final row without a newline`() = runBlocking {
        val binary = Files.createFile(temp.resolve("opera"))
        val workDir = temp.resolve("catalog")
        val process = CompletedProcess(
            (
                "country_code,country_name,host,ip_address,port\r\n" +
                    "AS,Asia,asia.example,198.51.100.2,8443"
                ).toByteArray(),
        )
        var command: List<String>? = null
        var invocationDir: File? = null
        var redirectsError = false
        val catalog = OperaDesktopServerCatalog(
            binary.toFile(),
            workDir.toFile(),
            processLauncher = { builder ->
                command = builder.command()
                invocationDir = builder.directory()
                redirectsError = builder.redirectErrorStream()
                process
            },
        )

        val rows = catalog.list(OperaDesktopRegion.AS)

        assertEquals(listOf(OperaDesktopServer("AS", "Asia", "asia.example", "198.51.100.2", 8443)), rows)
        val args = requireNotNull(command)
        assertTrue(args.containsAll(listOf(binary.toString(), "-list-proxies", "-country", "AS")))
        assertTrue(args.containsAll(listOf("-timeout", "10s", "-init-retries", "1", "-verbosity", "60")))
        assertTrue(requireNotNull(invocationDir).toPath().startsWith(workDir))
        assertTrue(redirectsError)
        assertTrue(Files.list(workDir).use { it.findAny().isEmpty })
    }

    @Test
    fun `missing binary is rejected before creating the catalog workspace`() = runBlocking {
        val workDir = temp.resolve("catalog")
        var launches = 0
        val catalog = OperaDesktopServerCatalog(
            temp.resolve("missing-opera").toFile(),
            workDir.toFile(),
            processLauncher = {
                launches++
                CompletedProcess(byteArrayOf())
            },
        )

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.list(OperaDesktopRegion.EU) }
        }

        assertEquals(0, launches)
        assertFalse(Files.exists(workDir))
    }

    @Test
    fun `non-directory catalog root is rejected without launching the runtime`() = runBlocking {
        val binary = Files.createFile(temp.resolve("opera"))
        val workDir = Files.createFile(temp.resolve("catalog-file"))
        var launches = 0
        val catalog = OperaDesktopServerCatalog(
            binary.toFile(),
            workDir.toFile(),
            processLauncher = {
                launches++
                CompletedProcess(byteArrayOf())
            },
        )

        assertThrows(IllegalStateException::class.java) {
            runBlocking { catalog.list(OperaDesktopRegion.EU) }
        }

        assertEquals(0, launches)
        assertTrue(Files.isRegularFile(workDir))
    }

    private open class CompletedProcess(output: ByteArray) : Process() {
        private val input = ByteArrayInputStream(output)
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }
}
