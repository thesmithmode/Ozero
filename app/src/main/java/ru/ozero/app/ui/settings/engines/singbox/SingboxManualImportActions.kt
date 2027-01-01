package ru.ozero.app.ui.settings.engines.singbox

import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.parser.Base64BundleParser
import ru.ozero.singboxsubscription.parser.RawShareLinksParser

interface SingboxManualImportActions {
    val manualImport: SingboxManualImport

    fun onShowAddManualLinksDialog(show: Boolean) = manualImport.showDialog(show)

    fun onManualLinksFieldChanged(input: String? = null, groupName: String? = null) =
        manualImport.changeFields(input, groupName)

    fun onConfirmManualLinks(): Job? = manualImport.confirm()

    suspend fun onImportFromFile(
        text: String,
        fileName: String?,
        dialogGeneration: Long = manualImport.fileDialogGeneration(),
    ) = manualImport.importFromFile(text, fileName, dialogGeneration)
}

class SingboxManualImport internal constructor(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<SingboxSettingsUiState>,
    private val groupDao: SubscriptionGroupDao,
    private val profileDao: ProxyProfileDao,
    private val groupCount: () -> Int,
    private val nextGroupOrder: suspend () -> Int,
) {
    private var manualImportJob: Job? = null

    internal fun showDialog(show: Boolean) {
        if (!show) manualImportJob?.cancel()
        uiState.update {
            if (show) {
                it.copy(
                    showAddManualLinksDialog = true,
                    showAddMenu = false,
                    manualLinksDialogGeneration = it.manualLinksDialogGeneration +
                        if (it.showAddManualLinksDialog) 0 else 1,
                )
            } else {
                it.closeManualDialog()
            }
        }
    }

    internal fun changeFields(input: String?, groupName: String?) = uiState.update {
        it.copy(
            manualLinksInput = input ?: it.manualLinksInput,
            manualLinksGroupName = groupName ?: it.manualLinksGroupName,
            manualLinksError = if (input != null) null else it.manualLinksError,
        )
    }

    internal fun confirm(): Job? {
        manualImportJob?.takeUnless { it.isCompleted }?.let { return it }
        val draft = uiState.value
        if (draft.manualLinksInput.isBlank()) {
            uiState.update { it.copy(manualLinksError = "empty") }
            return null
        }
        return scope.launch {
            uiState.update { it.copy(savingManualLinks = true) }
            try {
                saveManualDraft(draft)
            } catch (_: SQLiteException) {
                updateCurrentDraft(draft) { it.copy(manualLinksError = "storage") }
            } finally {
                uiState.update { it.copy(savingManualLinks = false) }
            }
        }.also { manualImportJob = it }
    }

    private suspend fun saveManualDraft(draft: SingboxSettingsUiState) {
        val prepared = prepareLocalProfiles(draft.manualLinksInput)
        if (prepared.isNullOrEmpty()) {
            updateCurrentDraft(draft) { it.copy(manualLinksError = if (prepared == null) "parse" else "unsupported") }
            return
        }
        insertLocalProfiles(draft.manualLinksGroupName.trim().ifEmpty { null }, prepared)
        updateCurrentDraft(draft) { it.closeManualDialog() }
    }

    private fun updateCurrentDraft(
        draft: SingboxSettingsUiState,
        update: (SingboxSettingsUiState) -> SingboxSettingsUiState,
    ) = uiState.update {
        if (it.manualLinksDialogGeneration == draft.manualLinksDialogGeneration) update(it) else it
    }

    // Large lists from either the clipboard or a document are decoded off the UI thread.
    private suspend fun prepareLocalProfiles(text: String): List<ProxyProfile>? = withContext(Dispatchers.Default) {
        val parsed = RawShareLinksParser.parse(text).ifEmpty { Base64BundleParser.parse(text) }
        if (parsed.isEmpty()) return@withContext null
        parsed.asSequence()
            .filter { ConfigBuilder.supportDecision(it) is BeanSupportDecision.Supported }
            .take(MAX_IMPORT_PROFILES)
            .mapIndexed { index, bean ->
                ProxyProfile(
                    groupId = 0L,
                    name = bean.name.ifBlank { "Server ${index + 1}" },
                    beanBlob = KryoSerializer.serialize(bean),
                    protocolType = RawUpdater.protocolTypeOf(bean),
                    userOrder = index,
                )
            }.toList()
    }

    internal fun fileDialogGeneration(): Long = uiState.value.manualLinksDialogGeneration

    internal suspend fun importFromFile(text: String, fileName: String?, dialogGeneration: Long) {
        val prepared = prepareLocalProfiles(text)
        val name = fileName?.substringBeforeLast(".")?.trim()?.ifEmpty { null }
        if (prepared.isNullOrEmpty()) {
            uiState.update {
                if (it.showAddManualLinksDialog || it.manualLinksDialogGeneration != dialogGeneration) {
                    return@update it
                }
                it.copy(
                    showAddManualLinksDialog = true,
                    manualLinksDialogGeneration = it.manualLinksDialogGeneration + 1,
                    manualLinksInput = text.take(2000),
                    manualLinksGroupName = name.orEmpty(),
                    manualLinksError = if (prepared == null) "parse" else "unsupported",
                )
            }
            return
        }
        insertLocalProfiles(name, prepared)
    }

    private suspend fun insertLocalProfiles(name: String?, prepared: List<ProxyProfile>) {
        val group = SubscriptionGroup(
            name = name ?: "Ozero-${groupCount() + 1}",
            subscriptionUrl = "",
            autoUpdate = false,
            userOrder = nextGroupOrder(),
        )
        groupDao.insertWithProfiles(group) { groupId ->
            profileDao.insertAll(prepared.map { it.copy(groupId = groupId) })
        }
    }

    private companion object {
        const val MAX_IMPORT_PROFILES = 2_000
    }
}

private fun SingboxSettingsUiState.closeManualDialog() = copy(
    showAddManualLinksDialog = false,
    manualLinksDialogGeneration = manualLinksDialogGeneration + if (showAddManualLinksDialog) 1 else 0,
    manualLinksInput = "",
    manualLinksGroupName = "",
    manualLinksError = null,
)
