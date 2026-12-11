package ru.ozero.engineopera

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class OperaProxyProcessTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `missing executable is rejected`() {
        val launcher = SubprocessOperaProxyLauncher(File(temp, "missing"), File(temp, "work"))
        assertThrows(IllegalArgumentException::class.java) {
            launcher.launch(OperaProxyConfig(), 18080)
        }
    }

    @Test
    fun `working directory cannot supply implicit upstream configuration`() {
        val binary = executable()
        val work = File(temp, "work").apply { mkdir() }
        File(work, "proxy-bypass.txt").writeText("*")
        val launcher = SubprocessOperaProxyLauncher(binary, work)
        assertThrows(IllegalStateException::class.java) {
            launcher.launch(OperaProxyConfig(), 18080)
        }
    }

    @Test
    fun `launch and repeated stop terminate subprocess`() {
        val launcher = SubprocessOperaProxyLauncher(executable(), File(temp, "work"))
        val process = launcher.launch(OperaProxyConfig(), 18080)
        try {
            assertTrue(process.alive)
        } finally {
            process.stop()
        }
        assertFalse(process.alive)
        process.stop()
    }

    private fun executable(): File = File(temp, "opera").apply {
        writeText("#!/bin/sh\nexec sleep 60\n")
        check(setExecutable(true))
    }

    @Test
    fun `manual endpoint file exists outside working directory only during the session`() {
        val work = File(temp, "work").apply { check(mkdir()) }
        val config = OperaProxyConfig(region = OperaRegion.AM, serverAddress = "example.com,192.0.2.7:443")
        val process = SubprocessOperaProxyLauncher(executable(), work).launch(config, 18080)
        val csv = try {
            assertTrue(process.exitCode == null)
            assertTrue(work.list().orEmpty().isEmpty())
            temp.listFiles().orEmpty().single { it.extension == "csv" }.also {
                assertTrue(it.readText() == "country_code,host,ip_address,port\nAM,example.com,192.0.2.7,443\n")
            }
        } finally {
            process.stop()
        }
        assertFalse(csv.exists())
        assertFalse(process.alive)
    }

    @Test
    fun `invalid endpoint and failed launches leave no endpoint files`() {
        val binary = executable().apply { writeText("#!/missing/interpreter\n") }
        val launcher = SubprocessOperaProxyLauncher(binary, File(temp, "work"))
        assertThrows(IllegalArgumentException::class.java) {
            launcher.launch(OperaProxyConfig(serverAddress = "bad"), 18080)
        }
        for (address in listOf(null, "example.com,192.0.2.7:443")) {
            assertThrows(java.io.IOException::class.java) {
                launcher.launch(OperaProxyConfig(serverAddress = address), 18080)
            }
            assertTrue(temp.listFiles().orEmpty().none { it.extension == "csv" })
        }
    }

    @Test
    fun `launcher rejects regular files used as directories and non executable binaries`() {
        val binary = executable()
        val file = File(temp, "file").apply { writeText("data") }
        assertThrows(IllegalStateException::class.java) {
            SubprocessOperaProxyLauncher(binary, file).launch(OperaProxyConfig(), 18080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SubprocessOperaProxyLauncher(file, temp).launch(OperaProxyConfig(), 18080)
        }
    }
}
