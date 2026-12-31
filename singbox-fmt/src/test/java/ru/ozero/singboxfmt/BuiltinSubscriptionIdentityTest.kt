package ru.ozero.singboxfmt

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test

class BuiltinSubscriptionIdentityTest {
    @Test
    fun `starter approval requires the exact source even after a mirror migration`() {
        val old = "https://old.example/list"
        val current = "https://new.example/list"
        val source = BuiltinSubscriptionIdentity.Preset("fixture", "main", current, listOf(old))
        val starters = BundledSubscriptionProfiles(mapOf(source to "approved"))
        assertEquals("approved", starters.body("fixture", "main", current))
        assertEquals(null, starters.body("fixture", "main", old))
        assertEquals(null, starters.body("other", "main", current))
        assertEquals(null, starters.body("fixture", "other", current))
        assertFailsWith<IllegalArgumentException> {
            BundledSubscriptionProfiles(mapOf(source to "one", source.copy(id = "other") to "two"))
                .body("fixture", "main", current)
        }
    }

    @Test
    fun `explicit aliases migrate old url markers without confusing providers or names`() {
        val old = "https://old.example/list"
        val current = "https://new.example/list"
        val other = "https://other.example/list"
        val first = BuiltinSubscriptionIdentity.Preset("singbox", "one", current, listOf(old))
        val second = BuiltinSubscriptionIdentity.Preset("portal", "one", other)
        val catalog = listOf(first, second)
        val oldHash = BuiltinSubscriptionPolicy.key(old, listOf(old))!!

        assertEquals(setOf(first.key), BuiltinSubscriptionIdentity.migrate(setOf(oldHash), catalog))
        assertEquals(
            setOf(first.key, "unrelated"),
            BuiltinSubscriptionIdentity.migrate(setOf(oldHash, "unrelated"), catalog),
        )
        assertEquals(first.key, BuiltinSubscriptionIdentity.find(old, catalog)?.key)
        assertEquals(first.key, BuiltinSubscriptionIdentity.find(current, catalog)?.key)
        assertEquals(second.key, BuiltinSubscriptionIdentity.find(other, catalog)?.key)
        assertEquals(null, BuiltinSubscriptionIdentity.find("https://unknown.example/list", catalog))
        assertFailsWith<IllegalArgumentException> {
            BuiltinSubscriptionIdentity.migrate(emptySet(), catalog + second.copy(url = old))
        }
    }
}
