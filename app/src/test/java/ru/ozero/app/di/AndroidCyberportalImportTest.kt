package ru.ozero.app.di

import android.app.Application
import androidx.room.Room
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AndroidCyberportalImportTest {
    private lateinit var db: SingboxDatabase
    private val first = CyberportalPack("CP-001", "first", "${CyberportalCatalog.ORIGIN}/CP-001")
    private val second = CyberportalPack("CP-002", "second", "${CyberportalCatalog.ORIGIN}/CP-002")

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), SingboxDatabase::class.java).build()
    }

    @After fun close() {
        db.close()
    }

    @Test fun `failure to read initial groups is a storage error`() {
        val dao = mockk<SubscriptionGroupDao>()
        coEvery { dao.getAll() } throws IllegalStateException("fixture")
        assertThrows(CyberportalStorageException::class.java) {
            runBlocking { AndroidCyberportalCatalog(db, dao).importCatalog() }
        }
    }

    @Test fun `deleted during request is not restored while new pack is added`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        dao.insert(SubscriptionGroup(name = "mine", subscriptionUrl = first.url))
        val atStart = dao.getAll().map { it.subscriptionUrl }
        dao.delete(dao.getByUrl(first.url)!!)
        saveCyberportalPacks(db, dao, listOf(first, second), atStart)
        assertEquals(listOf(second.url), dao.getAll().map { it.subscriptionUrl })
    }

    @Test fun `import retains existing settings and rolls back a failed batch`() = runBlocking {
        val dao = db.subscriptionGroupDao()
        val existing = SubscriptionGroup(name = "mine", subscriptionUrl = first.url, autoUpdate = false)
        dao.insert(existing)
        saveCyberportalPacks(db, dao, listOf(first, second))
        assertEquals(listOf("mine", "second"), dao.getAll().map { it.name })
        assertEquals(false, dao.getByUrl(first.url)!!.autoUpdate)
        dao.delete(dao.getByUrl(second.url)!!)
        val failing = object : SubscriptionGroupDao by dao {
            override suspend fun insert(group: SubscriptionGroup): Long {
                dao.insert(group)
                throw IllegalStateException("fixture")
            }
        }
        assertThrows(CyberportalStorageException::class.java) {
            runBlocking { saveCyberportalPacks(db, failing, listOf(second)) }
        }
        assertEquals(listOf("mine"), dao.getAll().map { it.name })
    }
}
