package ru.ozero.engineopera

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class OperaProxyServerCatalogTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `server listing discards credential preamble and sorts successful latency first`() = runTest {
        val binary = File(temp, "opera-list").apply {
            writeText(
                """#!/bin/sh
                |echo 'Proxy login: do-not-store'
                |echo 'Proxy password: do-not-store-either'
                |echo 'country_code,country_name,host,ip_address,port,speed_ms,speed_status'
                |echo 'EU,Europe,eu1.sec-tunnel.com,192.0.2.2,443,110,ok'
                |echo 'EU,Europe,eu2.sec-tunnel.com,192.0.2.1,443,,timeout'
                |echo 'EU,Europe,eu3.sec-tunnel.com,192.0.2.3,443,42,ok'
                |echo 'EU,Europe,eu4.sec-tunnel.com,192.0.2.3,443,55,ok'
                """.trimMargin(),
            )
            check(setExecutable(true))
        }
        val catalog = SubprocessOperaProxyServerCatalog(binary, File(temp, "catalog"))

        val servers = catalog.list(OperaRegion.EU)

        assertEquals(
            listOf("eu3.sec-tunnel.com", "eu4.sec-tunnel.com", "eu1.sec-tunnel.com", "eu2.sec-tunnel.com"),
            servers.map { it.host },
        )
        assertEquals(listOf(42L, 55L, 110L, null), servers.map { it.latencyMs })
        assertEquals("192.0.2.3:443", servers.first().address)
    }

    @Test
    fun `server listing parses quoted csv and rejects malformed rows`() = runTest {
        val binary = script(
            """echo 'country_code,country_name,host,ip_address,port,speed_ms,speed_status'
                |echo 'EU,"Europe ""West"", Zone",eu1.sec-tunnel.com,192.0.2.1,443,0,ok'
                |echo 'EU,Europe,eu1.sec-tunnel.com,192.0.2.1,443,-1,negative latency duplicate'
                |echo 'EU,Europe,eu2.sec-tunnel.com,192.0.2.2,443,invalid,"unknown latency"'
                |echo 'EU,too,few,fields'
                |echo 'EU,Europe,bad-port.sec-tunnel.com,192.0.2.3,nope,15,invalid port'
                |echo 'EU,Europe,zero-port.sec-tunnel.com,192.0.2.3,0,15,invalid port'
                |echo 'EU,Europe,high-port.sec-tunnel.com,192.0.2.3,65536,15,invalid port'
                |echo 'EU,Europe,bad-ip.sec-tunnel.com,256.0.0.1,443,15,invalid ip'
                |echo 'EU,Europe,bad-host.sec-tunnel.com,not-an-ip,443,15,invalid ip'
                |echo 'EU,"unterminated,eu3.sec-tunnel.com,192.0.2.4,443,15,invalid csv'
            """.trimMargin(),
        )

        val servers = SubprocessOperaProxyServerCatalog(
            binary,
            File(temp, "catalog-boundaries"),
        ).list(OperaRegion.EU)

        assertEquals(listOf("eu1.sec-tunnel.com", "eu2.sec-tunnel.com"), servers.map { it.host })
        assertEquals("Europe \"West\", Zone", servers.first().countryName)
        assertEquals(listOf(0L, null), servers.map { it.latencyMs })
    }

    @Test
    fun `listing without csv header ignores preamble rows`() = runTest {
        val binary = script(
            """echo 'Opera proxy catalog'
                |echo 'EU,Europe,eu1.sec-tunnel.com,192.0.2.1,443,20,ok'
            """.trimMargin(),
        )

        assertEquals(
            emptyList<OperaProxyServer>(),
            SubprocessOperaProxyServerCatalog(binary, File(temp, "catalog-no-header")).list(OperaRegion.EU),
        )
    }

    private fun script(body: String): File = File(temp, "opera-list-${System.nanoTime()}").apply {
        writeText("#!/bin/sh\n$body\n")
        check(setExecutable(true))
    }

    @Test
    fun `catalog orders unmeasured endpoints by host and drops invalid addresses`() = runTest {
        val binary = script(
            """echo 'country_code,country_name,host,ip_address,port,speed_ms'
                |echo 'EU,Europe,z.example.com,192.0.2.1,65535'
                |echo 'EU,Europe,a.example.com,192.0.2.2,1,-1'
                |echo 'EU,Europe,b.example.com, ,443,1'
                |echo 'EU,Europe,c.example.com,192.0.2.4/32,443,2'
                |echo 'EU,Europe,d.example.com,192.0.2.5,443,3'
                |echo 'EU,Europe,e.example.com,192.0.2.6,443,3'
            """.trimMargin(),
        )
        val work = File(temp, "existing").apply { check(mkdir()) }

        val rows = SubprocessOperaProxyServerCatalog(binary, work).list(OperaRegion.EU)

        assertEquals(listOf("d.example.com", "e.example.com", "a.example.com", "z.example.com"), rows.map { it.host })
        assertEquals(listOf(3L, 3L, null, null), rows.map { it.latencyMs })
        assertEquals(emptyList<String>(), work.list()?.toList())
    }
}
