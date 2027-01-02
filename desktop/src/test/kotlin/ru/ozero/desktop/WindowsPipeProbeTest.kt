package ru.ozero.desktop

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class WindowsPipeProbeTest {
    @Test
    fun `reports early and late inherited and noninherited pipe results separately`() {
        val stages = mutableListOf<String>()
        val calls = mutableListOf<Boolean>()
        for (point in WindowsPipeProbe.Point.entries) {
            WindowsPipeProbe.reportAt(point, stages::add) { inherited ->
                calls += inherited
                if (inherited) "pipe-probe-access-denied" else "pipe-probe-ok"
            }
        }
        assertEquals(listOf(true, false, true, false), calls)
        assertEquals(
            listOf(
                "package:pipe-early-inherited-pipe-probe-access-denied",
                "package:pipe-early-noninherited-pipe-probe-ok",
                "package:pipe-late-inherited-pipe-probe-access-denied",
                "package:pipe-late-noninherited-pipe-probe-ok",
            ),
            stages,
        )
    }

    @Test
    fun `explicit private ACL probe reports only a fixed stage`() {
        val stages = mutableListOf<String>()
        WindowsPipeProbe.reportPrivate(stages::add) { "pipe-probe-ok" }
        WindowsPipeProbe.reportPrivate(stages::add) { error("secret") }
        assertEquals(
            listOf("package:pipe-private-pipe-probe-ok", "package:pipe-private-pipe-probe-unavailable"),
            stages,
        )
    }

    @Test
    fun `private ACL permits a pipe for the current Windows user`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assertEquals("pipe-probe-ok", WindowsPrivatePipeProbe.probe())
    }

    @Test
    fun `successful probe closes both handles and reports success`() {
        val closed = mutableListOf<Pointer>()
        val stage = WindowsPipeProbe.probe(
            create = { read, write ->
                read.value = Pointer.createConstant(11)
                write.value = Pointer.createConstant(12)
                1
            },
            lastError = { error("not called on success") },
            close = {
                closed += it
                1
            },
        )
        assertEquals("pipe-probe-ok", stage)
        assertEquals(listOf(Pointer.createConstant(11), Pointer.createConstant(12)), closed)
    }

    @Test
    fun `failure reports only its fixed category and closes returned handles`() {
        val closed = mutableListOf<Pointer>()
        val stage = WindowsPipeProbe.probe(
            create = { read, _ ->
                read.value = Pointer.createConstant(11)
                0
            },
            lastError = { 5 },
            close = {
                closed += it
                1
            },
        )
        assertEquals("pipe-probe-access-denied", stage)
        assertEquals(listOf(Pointer.createConstant(11)), closed)
        assertEquals("pipe-probe-other-error", WindowsPipeProbe.probe({ _, _ -> 0 }, { 87 }, { 1 }))
    }

    @Test
    fun `missing handle or failed close is never reported as success`() {
        assertEquals(
            "pipe-probe-invalid-handles",
            WindowsPipeProbe.probe({ _, _ -> 1 }, { 0 }, { 1 }),
        )
        val closed = mutableListOf<Pointer>()
        assertEquals(
            "pipe-probe-close-failed",
            WindowsPipeProbe.probe(
                { read: PointerByReference, write: PointerByReference ->
                    read.value = Pointer.createConstant(11)
                    write.value = Pointer.createConstant(12)
                    1
                },
                { 0 },
                {
                    closed += it
                    if (closed.size == 1) 0 else 1
                },
            ),
        )
        assertEquals(2, closed.size)
    }

    @Test
    fun `exception after a handle is returned still closes it`() {
        val closed = mutableListOf<Pointer>()
        assertEquals(
            "pipe-probe-unavailable",
            WindowsPipeProbe.probe(
                { read, _ ->
                    read.value = Pointer.createConstant(11)
                    error("private text")
                },
                { 0 },
                {
                    closed += it
                    1
                },
            ),
        )
        assertEquals(listOf(Pointer.createConstant(11)), closed)
    }
}
