package ru.ozero.singboxfmt

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test

class BuiltinSubscriptionIdentityTest {
    private val release = BundledSubscriptionProfiles.Release(
        version = 13, sizeBytes = 3, sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
    )
    private val payload = BundledSubscriptionProfiles.Payload(13, "abc".encodeToByteArray())

    @Test
    fun `a managed bundle must match an independent trusted release before decoding`() {
        val source = BuiltinSubscriptionIdentity.Preset("fixture", "main", "https://new.example/list")
        fun body(
            expected: BundledSubscriptionProfiles.Release = release,
            received: BundledSubscriptionProfiles.Payload = payload,
            origin: BuiltinSubscriptionIdentity.Preset = source,
        ) = BundledSubscriptionProfiles(mapOf(source to expected), mapOf(origin to received))
            .body(source.provider, source.id, source.url)

        assertEquals("abc", body())
        assertEquals(null, body(release.copy(version = 14)))
        assertEquals(null, body(release.copy(sizeBytes = 4)))
        assertEquals(null, body(release.copy(sha256 = "0".repeat(64))))
        assertEquals(null, body(received = BundledSubscriptionProfiles.Payload(13, "abd".encodeToByteArray())))
        assertEquals(null, body(origin = source.copy(provider = "other")))
        assertEquals(null, body(origin = source.copy(id = "other")))
        assertEquals(null, body(origin = source.copy(url = "https://old.example/list")))
        assertEquals(
            null,
            BundledSubscriptionProfiles(emptyMap(), mapOf(source to payload))
                .body(source.provider, source.id, source.url),
        )
    }

    @Test
    fun `starter approval requires the exact source even after a mirror migration`() {
        val old = "https://old.example/list"
        val current = "https://new.example/list"
        val source = BuiltinSubscriptionIdentity.Preset("fixture", "main", current, listOf(old))
        val starters = BundledSubscriptionProfiles(mapOf(source to release), mapOf(source to payload))
        assertEquals("abc", starters.body("fixture", "main", current))
        assertEquals(null, starters.body("fixture", "main", old))
        assertEquals(null, starters.body("other", "main", current))
        assertEquals(null, starters.body("fixture", "other", current))
        assertFailsWith<IllegalArgumentException> {
            BundledSubscriptionProfiles(mapOf(source to release, source.copy(id = "other") to release), emptyMap())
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
