package ru.ozero.desktop.engines.byedpi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ByeDpiDesktopArgumentsBoundaryTest {
    @Test
    fun `accepts numeric option boundaries in separated and attached forms`() {
        val command = "-e -128 -e255 -a0 --def-ttl=2147483647 -b 1 -c2147483647 -t1 -u0"

        assertEquals(
            listOf("-e", "-128", "-e255", "-a0", "--def-ttl=2147483647", "-b", "1", "-c2147483647", "-t1", "-u0"),
            ByeDpiDesktopArguments.parse(command),
        )
    }

    @Test
    fun `rejects numeric values outside supported ranges`() {
        listOf(
            "-e -129",
            "-e 256",
            "-e 999999999999999999999",
            "-a -1",
            "--def-ttl=2147483648",
            "-b 0",
            "-b 2147483648",
            "-c 2147483648",
            "-t 0",
            "-u-1",
        ).forEach { command -> assertNull(ByeDpiDesktopArguments.parse(command), command) }
    }

    @Test
    fun `accepts positional and range values with documented token shapes`() {
        val command = "-d-12:3:4+AbZ -f 0 --oob=1:2:3 -q-1 --round=1-2 --pf=80-443"

        assertEquals(
            listOf("-d-12:3:4+AbZ", "-f", "0", "--oob=1:2:3", "-q-1", "--round=1-2", "--pf=80-443"),
            ByeDpiDesktopArguments.parse(command),
        )
        listOf("-d 1:2", "--round=1--2", "--pf=80-abc").forEach { invalid ->
            assertNull(ByeDpiDesktopArguments.parse(invalid), invalid)
        }
    }

    @Test
    fun `checks character allowlists and inline payload shapes`() {
        val command = "--proto=thui, --mod-http=hdr, --auto=trs,nc --fake-tls-mod=r -L3 -l:abc " +
            "-H:node.example-1 -j:192.0.2.1/24"

        assertEquals(
            listOf(
                "--proto=thui,",
                "--mod-http=hdr,",
                "--auto=trs,nc",
                "--fake-tls-mod=r",
                "-L3",
                "-l:abc",
                "-H:node.example-1",
                "-j:192.0.2.1/24",
            ),
            ByeDpiDesktopArguments.parse(command),
        )
        listOf(
            "--proto=",
            "--mod-http=H",
            "--auto=xyz",
            "--fake-tls-mod=x",
            "-L4",
            "-l:",
            "-H:",
            "-j:",
        ).forEach { invalid -> assertNull(ByeDpiDesktopArguments.parse(invalid), invalid) }
    }

    @Test
    fun `empty input and valueless options are rejected while linux flags follow platform support`() {
        assertNull(ByeDpiDesktopArguments.parse(""))
        assertNull(ByeDpiDesktopArguments.parse("   "))
        assertNull(ByeDpiDesktopArguments.parse("-"))
        assertNull(ByeDpiDesktopArguments.parse("bare-word"))
        assertNull(ByeDpiDesktopArguments.parse("--no-ipv6=unexpected"))

        val linux = System.getProperty("os.name").orEmpty().contains("Linux", ignoreCase = true)
        assertEquals(if (linux) listOf("-F") else null, ByeDpiDesktopArguments.parse("-F"))
    }
}
