package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class InstalledLinuxNetworkSnapshotTest {
    @Test
    fun `mismatch markers expose only fixed categories`() {
        val before = List(5) { "private-before-$it" }
        assertEquals(emptyList<String>(), networkMismatchStages(before, before))
        assertEquals(
            listOf("network-mismatch-ipv4-routes", "network-mismatch-ipv6-rules"),
            networkMismatchStages(
                before,
                before.mapIndexed { index, value ->
                    if (index == 1 || index == 4) "private-after" else value
                },
            ),
        )
        assertEquals(5, networkMismatchStages(before, List(5) { "changed" }).size)
        assertThrows(IllegalArgumentException::class.java) { networkMismatchStages(before, emptyList()) }
    }

    @Test
    fun `independent routes and object keys may be reordered without losing duplicate routes`() {
        val first = """[{"dst":"b","metric":4},{"dst":"a","dev":"x"},{"dst":"b","metric":5}]"""
        val reordered = """[{"dev":"x","dst":"a"},{"metric":4,"dst":"b"},{"metric":5,"dst":"b"}]"""
        val reversedSamePrefix = """[{"dst":"a","dev":"x"},{"dst":"b","metric":5},{"dst":"b","metric":4}]"""
        val missing = """[{"dst":"a","dev":"x"},{"dst":"b","metric":4}]"""
        assertEquals(routes(first), routes(reordered))
        assertNotEquals(routes(first), routes(reversedSamePrefix))
        assertNotEquals(routes(first), routes(missing))
        assertNotEquals(routes(first), routes(reordered.replace("metric\":5", "metric\":6")))
    }

    @Test
    fun `default routes retain their relative order and nested arrays stay ordered`() {
        val original = """[{"dev":"x"},{"dst":"a","multipath":[{"dev":"x"},{"dev":"y"}]},
            {"dst":"default","dev":"y"}]"""
        val reordered = """[{"dst":"a","multipath":[{"dev":"x"},{"dev":"y"}]},
            {"dev":"x"},{"dev":"y","dst":"default"}]"""
        assertEquals(routes(original), routes(reordered))
        val swappedHops = reordered.replace("{\"dev\":\"x\"},{\"dev\":\"y\"}", "{\"dev\":\"y\"},{\"dev\":\"x\"}")
        assertNotEquals(routes(original), routes(swappedHops))
        val swappedDefaults = """[{"dst":"default","dev":"y"},{"dev":"x"},
            {"dst":"a","multipath":[{"dev":"x"},{"dev":"y"}]}]"""
        assertNotEquals(routes(original), routes(swappedDefaults))
    }

    @Test
    fun `interface and rule entry order remains significant`() {
        val first = """[{"priority":1},{"priority":2}]"""
        val reversed = """[{"priority":2},{"priority":1}]"""
        assertNotEquals(canonicalNetworkEntries(first, false), canonicalNetworkEntries(reversed, false))
    }

    @Test
    fun `malformed and non object snapshots fail closed`() {
        val invalid = listOf(
            "", "{}", "[null]", "[1]", "[{}] trailing", "[{\"dst\":1}]", "[{\"x\":\"\\q\"}]",
        )
        for (input in invalid) {
            assertThrows(RuntimeException::class.java) { routes(input) }
        }
    }

    @Test
    fun `single route still requires a string destination`() {
        assertThrows(RuntimeException::class.java) { routes("""[{"dst":1}]""") }
        assertThrows(RuntimeException::class.java) { routes("""[{"dst":null}]""") }
        assertEquals("[{\"dev\":\"lo\"}]", routes("""[{"dev":"lo"}]"""))
    }

    private fun routes(json: String) = canonicalNetworkEntries(json, true)
}
