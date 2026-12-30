package ru.ozero.app.di

import androidx.room.withTransaction
import java.net.URI
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack
import ru.ozero.enginescore.settings.planCyberportalImport
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.parser.CyberportalHttp

class AndroidCyberportalCatalog @Inject constructor(
    private val database: SingboxDatabase,
    private val groups: SubscriptionGroupDao,
) {
    suspend fun importCatalog() = withContext(Dispatchers.IO) {
        val existingAtStart = storageOperation { groups.getAll().map { it.subscriptionUrl } }
        val http = CyberportalHttp(SubscriptionTrustClientFactory.createSystem(), CyberportalCatalog.CATALOG_URL)
        val body = http.get(URI(CyberportalCatalog.CATALOG_URL), true)
        val packs = CyberportalCatalog { _, _ -> body }.fetch()
        currentCoroutineContext().ensureActive()
        saveCyberportalPacks(database, groups, packs, existingAtStart)
    }
}

class CyberportalStorageException(cause: Throwable) : Exception(cause)

private suspend fun <T> storageOperation(block: suspend () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    throw CyberportalStorageException(failure)
}

internal suspend fun saveCyberportalPacks(
    database: SingboxDatabase,
    groups: SubscriptionGroupDao,
    packs: List<CyberportalPack>,
    existingAtStart: Collection<String> = emptyList(),
) = storageOperation {
    database.withTransaction {
        val existing = groups.getAll()
        var order = (existing.maxOfOrNull { it.userOrder } ?: -1) + 1
        planCyberportalImport(packs, existing.map { it.subscriptionUrl }, existingAtStart).forEach { pack ->
            currentCoroutineContext().ensureActive()
            groups.insert(SubscriptionGroup(name = pack.label, subscriptionUrl = pack.url, userOrder = order++))
        }
        currentCoroutineContext().ensureActive()
    }
}
