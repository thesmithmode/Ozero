package ru.ozero.singboxsubscription

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity.Preset
import ru.ozero.singboxfmt.BundledSubscriptionProfiles
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BundledProfileInstallerTest {
    private val transactions = Executors.newSingleThreadExecutor()
    private val transactionId = ThreadLocal<Int>()
    private val database = mockk<SingboxDatabase>(relaxUnitFun = true) {
        every { transactionExecutor } returns transactions
        every { suspendingTransactionId } returns transactionId
    }
    private val groups = FakeSubscriptionGroupDao()
    private val profiles = FakeProxyProfileDao()
    private val preset = Preset("fixture", "starter", "https://catalog.example/sub")
    private val group = SubscriptionGroup(id = 31L, name = "Fixture", subscriptionUrl = preset.url, isBuiltin = true)

    @AfterEach
    fun closeExecutor() {
        transactions.shutdownNow()
    }

    @Test
    fun `unknown or unusable starter falls back to inserting group metadata once`() = runBlocking {
        val missing = BundledProfileInstaller(database, profiles)
        assertTrue(missing.insert(groups, group, preset.provider, preset.id))
        val unsupported = installer("the fixture contains no usable profile")
        assertFalse(unsupported.insert(groups, group, preset.provider, preset.id))
        assertEquals(listOf(group), groups.groups)
        assertTrue(profiles.profiles.isEmpty())
        verify(exactly = 0) { database.transactionExecutor }
    }

    @Test
    fun `starter cannot overwrite prior refresh metadata or an exhausted generation`() = runBlocking {
        val installer = installer(STARTER)
        val previous = listOf(
            group.copy(refreshGeneration = Long.MAX_VALUE),
            group.copy(lastServerCount = 1),
            group.copy(lastUpdated = 1L),
            group.copy(expiryDate = 1L),
        )
        for (stored in previous) {
            groups.insert(stored)
            installer.fillEmpty(groups, stored, preset.provider, preset.id)
            assertEquals(stored, groups.getById(stored.id))
        }

        groups.insert(group)
        BundledProfileInstaller(database, profiles).fillEmpty(groups, group, preset.provider, preset.id)
        assertEquals(group, groups.getById(group.id))
        assertTrue(profiles.profiles.isEmpty())
        verify(exactly = 0) { database.transactionExecutor }
    }

    @Test
    fun `verified starter is installed under the assigned group id without duplicating rows`() = runBlocking {
        val installer = installer(STARTER)
        val autoId = group.copy(id = 0L)
        assertTrue(installer.insert(groups, autoId, preset.provider, preset.id))
        assertFalse(installer.insert(groups, autoId, preset.provider, preset.id))

        val saved = groups.groups.single()
        assertTrue(saved.id > 0L)
        assertEquals(1, saved.lastServerCount)
        val profile = profiles.profiles.single()
        assertEquals(saved.id, profile.groupId)
        assertEquals("Starter", profile.name)
    }

    @Test
    fun `fill rechecks the current group and its row ids before writing`() = runBlocking {
        val installer = installer(STARTER)
        val current = group.copy(name = "Updated elsewhere")
        groups.insert(current)
        installer.fillEmpty(groups, group, preset.provider, preset.id)
        groups.profileGroupIds += current.id
        installer.fillEmpty(groups, current, preset.provider, preset.id)

        assertEquals(current, groups.getById(group.id))
        assertTrue(profiles.profiles.isEmpty())
    }

    @Test
    fun `fill advances generation only if a refresh may be in flight`() = runBlocking {
        val installer = installer(STARTER)
        for ((index, attemptedAt) in listOf(0L, 25L).withIndex()) {
            val empty = group.copy(id = group.id + index, refreshGeneration = 8L, lastAttemptAt = attemptedAt)
            groups.insert(empty)
            installer.fillEmpty(groups, empty, preset.provider, preset.id)

            val expectedGeneration = if (attemptedAt == 0L) 8L else 9L
            assertEquals(
                empty.copy(lastServerCount = 1, refreshGeneration = expectedGeneration),
                groups.getById(empty.id),
            )
            assertEquals("Starter", profiles.profiles.single { it.groupId == empty.id }.name)
        }
    }

    private fun installer(body: String): BundledProfileInstaller {
        val bytes = body.encodeToByteArray()
        val checksum = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val catalog = BundledSubscriptionProfiles(
            trusted = mapOf(preset to BundledSubscriptionProfiles.Release(1L, bytes.size, checksum)),
            supplied = mapOf(preset to BundledSubscriptionProfiles.Payload(1L, bytes)),
        )
        return BundledProfileInstaller(database, profiles, catalog)
    }

    private companion object {
        const val STARTER = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@starter.example:443#Starter"
    }
}
