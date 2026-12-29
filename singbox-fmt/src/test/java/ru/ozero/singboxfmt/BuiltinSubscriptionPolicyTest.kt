package ru.ozero.singboxfmt

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.jupiter.api.Test

class BuiltinSubscriptionPolicyTest {
    private val first = "https://first.example/list"
    private val second = "https://second.example/list"
    private val catalog = listOf(first, second)

    @Test
    fun `only known trimmed urls receive stable opaque keys`() {
        val key = assertNotNull(BuiltinSubscriptionPolicy.key("  $first  ", catalog))
        assertEquals(key, BuiltinSubscriptionPolicy.key(first, catalog))
        assertNull(BuiltinSubscriptionPolicy.key("https://user:secret@private.example/list", catalog))
        assertNull(BuiltinSubscriptionPolicy.key("$first?secret=value", catalog))
        assertEquals(false, key.contains(first))
    }

    @Test
    fun `automatic selection excludes present and previously added presets and duplicates`() {
        val seen = setOf(assertNotNull(BuiltinSubscriptionPolicy.key(first, catalog)))
        assertEquals(emptyList(), BuiltinSubscriptionPolicy.missing(catalog + first, listOf(" $second "), seen, true))
        assertEquals(listOf(second), BuiltinSubscriptionPolicy.missing(catalog + second, emptyList(), seen, true))
    }

    @Test
    fun `manual restoration allows previously added but excludes present presets`() {
        val seen = setOf(assertNotNull(BuiltinSubscriptionPolicy.key(first, catalog)))
        assertEquals(listOf(first), BuiltinSubscriptionPolicy.missing(catalog, listOf(second), seen, false))
    }
}
