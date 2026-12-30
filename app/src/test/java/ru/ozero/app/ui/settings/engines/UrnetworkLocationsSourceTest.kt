package ru.ozero.app.ui.settings.engines

import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class UrnetworkLocationsSourceTest {
    @Test
    fun `sentinel — init обязан retry refresh пока bridge не готов`() {
        val source = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkLocationsViewModel.kt",
        ).readText()
        val initBlock = source.substringAfter("init {").substringBefore("\n    }\n")
        assertTrue(
            initBlock.contains("REFRESH_RETRY_ATTEMPTS") && initBlock.contains("refreshOnce()"),
            "init обязан retry refreshOnce пока bridge не готов — иначе stuck в NotConnected",
        )
        assertTrue(
            source.contains("REFRESH_RETRY_ATTEMPTS = ") &&
                Regex("REFRESH_RETRY_ATTEMPTS\\s*=\\s*(\\d+)").find(source)!!.groupValues[1].toInt() >= 5,
            "REFRESH_RETRY_ATTEMPTS обязан быть >= 5",
        )
    }

    @Test
    fun `sentinel — init использует collectLatest а не collect`() {
        val source = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkLocationsViewModel.kt",
        ).readText()
        val initBlock = source.substringAfter("init {").substringBefore("fun refresh()")
        assertTrue(
            initBlock.contains("collectLatest"),
            "init обязан использовать collectLatest для cancel semantics при active=false",
        )
        kotlin.test.assertFalse(
            initBlock.contains(".collect {"),
            "init не должен использовать .collect — только collectLatest",
        )
    }

    @Test
    fun `sentinel — search query не пишется в logs`() {
        val source = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkLocationsViewModel.kt",
        ).readText()
        val updateBody = source
            .substringAfter("private fun updateLocations(")
            .substringBefore("private fun applyFilter")
        val setSearchBody = source
            .substringAfter("fun setSearchQuery(")
            .substringBefore("fun setProvidePaused")
        kotlin.test.assertFalse(
            updateBody.contains("${'$'}{searchQuery.value}"),
            "updateLocations не должен писать searchQuery.value в Log.i",
        )
        kotlin.test.assertFalse(
            setSearchBody.contains("filterLocations(" + '$'),
            "setSearchQuery не должен писать query в persistent warning logs",
        )
    }

    @Test
    fun `sentinel — selectLocation и setProvidePaused используют update а не value assignment`() {
        val source = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkLocationsViewModel.kt",
        ).readText()
        val selectBody = source
            .substringAfter("fun selectLocation(")
            .substringBefore("private fun startSwitchingIndicator")
        kotlin.test.assertFalse(
            selectBody.contains("_uiState.value = current.copy"),
            "selectLocation не должен использовать read-modify-write через value=copy — race condition",
        )
        assertTrue(
            selectBody.contains("_uiState.update"),
            "selectLocation обязан использовать _uiState.update для атомарного обновления",
        )
        val pauseBody = source.substringAfter("fun setProvidePaused(").substringBefore("private fun updateLocations")
        kotlin.test.assertFalse(
            pauseBody.contains("_uiState.value = current.copy"),
            "setProvidePaused не должен использовать read-modify-write через value=copy — race condition",
        )
        assertTrue(
            pauseBody.contains("_uiState.update"),
            "setProvidePaused обязан использовать _uiState.update для атомарного обновления",
        )
        val filterBody = source
            .substringAfter("private fun applyFilter(")
            .substringBefore("private fun teardownLocationsVc")
        kotlin.test.assertFalse(
            filterBody.contains("_uiState.value = UrnetworkSettingsUiState.Ready"),
            "applyFilter не должен использовать _uiState.value = Ready — race condition",
        )
        assertTrue(
            filterBody.contains("_uiState.update"),
            "applyFilter обязан использовать _uiState.update для атомарного обновления",
        )
    }

    @Test
    fun `sentinel — updateLocations читает regions, cities и bestMatches из FilteredLocations`() {
        val source = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkLocationsViewModel.kt",
        ).readText()
        val updateBody = source
            .substringAfter("private fun updateLocations(")
            .substringBefore("private fun buildLocationList")
        assertTrue(
            updateBody.contains("filtered.regions"),
            "updateLocations обязан читать filtered.regions — иначе регионы никогда не загружаются",
        )
        assertTrue(
            updateBody.contains("filtered.cities"),
            "updateLocations обязан читать filtered.cities — иначе города никогда не загружаются",
        )
        assertTrue(
            updateBody.contains("filtered.bestMatches"),
            "updateLocations обязан читать filtered.bestMatches — иначе SDK top-matches " +
                "не попадают в UI (Москва пустая при поиске)",
        )
    }

    @Test
    fun `sentinel — UrnetworkSettingsUiState_Ready содержит поля regions, cities, bestMatches`() {
        val source = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkLocationsViewModel.kt",
        ).readText()
        val readyBlock = source.substringAfter("data class Ready(").substringBefore(") : UrnetworkSettingsUiState")
        assertTrue(readyBlock.contains("regions"), "UrnetworkSettingsUiState.Ready обязан иметь поле regions")
        assertTrue(readyBlock.contains("cities"), "UrnetworkSettingsUiState.Ready обязан иметь поле cities")
        assertTrue(
            readyBlock.contains("bestMatches"),
            "UrnetworkSettingsUiState.Ready обязан иметь поле bestMatches — " +
                "иначе SDK best matches не попадут в UI (Москва пустая при поиске Mos)",
        )
    }

    @Test
    fun `sentinel — LazyColumn items в location picker используют identityHashCode для ключа`() {
        val source = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkEngineSettingsScreen.kt",
        ).readText()
        assertTrue(source.contains("System.identityHashCode(item.location)"))
        mapOf("bm" to "bestMatches", "c" to "countries", "r" to "regions", "ct" to "cities").forEach { (key, section) ->
            assertTrue(source.contains("rows(\"$key\", ready.$section)"))
        }
        val shared = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "../shared-ui/src/main/kotlin/ru/ozero/app/ui/settings/engines/UrnetworkLocationScreen.kt",
        ).readText()
        assertTrue(shared.contains("key = { group.rows[it].key }"))
    }

    @Test
    fun `sentinel — SettingsCard не имеет параметра showProvide — ProvideSection всегда видна`() {
        val source = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkEngineSettingsScreen.kt",
        ).readText()
        val settingsCardSignature = source
            .substringAfter("private fun settingsModel(")
            .substringBefore(") {")
        kotlin.test.assertFalse(
            settingsCardSignature.contains("showProvide"),
            "SettingsCard не должен иметь параметр showProvide — ProvideSection показывается всегда",
        )
        val settingsCardBody = source
            .substringAfter("private fun settingsModel(")
        kotlin.test.assertTrue(settingsCardBody.contains("provide = UrnetworkProvideState("))
        kotlin.test.assertFalse(
            settingsCardBody.contains("if (showProvide)"),
            "SettingsCard не должен содержать if(showProvide) — ProvideSection показывается всегда",
        )
    }

    @Test
    fun `sentinel — NotConnected branch содержит UrnetworkBalanceCard`() {
        val directory = java.io.File(
            System.getProperty("user.dir") ?: ".",
            "../shared-ui/src/main/kotlin/ru/ozero/app/ui/settings/engines",
        )
        val branch = directory.resolve("UrnetworkSettingsScreen.kt").readText()
            .substringAfter("locations == null ->").substringBefore("else ->")
        assertTrue(branch.contains("UrnetworkDisconnectedContent("))
        val disconnected = directory.resolve("UrnetworkSettingsCard.kt").readText()
            .substringAfter("fun UrnetworkDisconnectedContent(").substringBefore("@Composable")
        assertTrue(disconnected.contains("UrnetworkBalanceCard(balance)"))
    }
}
