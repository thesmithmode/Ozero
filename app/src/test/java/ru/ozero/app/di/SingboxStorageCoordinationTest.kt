package ru.ozero.app.di

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingboxStorageCoordinationTest {
    @Test
    fun restoreAndRefreshSerializeOppositeStoreOrders() = runBlocking {
        val preferences = Mutex()
        val database = Mutex()
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val restoreEntered = CompletableDeferred<Unit>()
        val refresh = async {
            withSingboxStorageCoordination {
                preferences.withLock {
                    refreshEntered.complete(Unit)
                    releaseRefresh.await()
                    database.withLock { }
                }
            }
        }
        refreshEntered.await()
        val restore = async {
            withSingboxStorageCoordination {
                database.withLock {
                    restoreEntered.complete(Unit)
                    preferences.withLock { }
                }
            }
        }
        yield()
        assertFalse(restoreEntered.isCompleted)
        releaseRefresh.complete(Unit)
        withTimeout(5_000) {
            refresh.await()
            restore.await()
        }
        assertTrue(restoreEntered.isCompleted)
    }
}
