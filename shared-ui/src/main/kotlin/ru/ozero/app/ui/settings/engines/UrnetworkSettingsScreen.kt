package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Null screen data means loading. A loaded screen without a location catalog is disconnected. */
data class UrnetworkScreenData(
    val balance: UrnetworkBalanceCardState,
    val settings: UrnetworkSettingsState,
    val actions: UrnetworkSettingsActions,
    val locations: UrnetworkLocationCatalog?,
    val banner: Pair<String, String>? = null,
)

data class UrnetworkLocationCatalog(
    val header: UrnetworkLocationHeaderState,
    val bestMatchesTitle: String,
    val regionsTitle: String,
    val citiesTitle: String,
    val bestMatches: List<UrnetworkLocationRowState>,
    val countries: List<UrnetworkLocationRowState>,
    val regions: List<UrnetworkLocationRowState>,
    val cities: List<UrnetworkLocationRowState>,
    val onQueryChange: (String) -> Unit,
    val onSelectBest: () -> Unit,
    val onSelectLocation: (String) -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UrnetworkSettingsScreen(
    title: String,
    connectFirst: String,
    backLabel: String,
    data: UrnetworkScreenData?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.testTag("urnetwork_settings"),
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("urnetwork_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
                    }
                },
            )
        },
    ) { padding ->
        val content = contentModifier.fillMaxSize().padding(padding)
        val locations = data?.locations
        when {
            data == null -> UrnetworkLoadingContent(content)
            locations == null -> UrnetworkDisconnectedContent(
                modifier = content.padding(16.dp),
                banner = data.banner,
                balance = data.balance,
                connectFirst = connectFirst,
                settings = data.settings,
                actions = data.actions,
            )
            else -> UrnetworkReadyContent(
                modifier = content,
                banner = data.banner,
                balance = data.balance,
                settings = data.settings,
                actions = data.actions,
                header = locations.header,
                groups = listOf(
                    UrnetworkLocationGroupState(locations.bestMatchesTitle, locations.bestMatches),
                    UrnetworkLocationGroupState(null, locations.countries),
                    UrnetworkLocationGroupState(locations.regionsTitle, locations.regions),
                    UrnetworkLocationGroupState(locations.citiesTitle, locations.cities),
                ),
                onQueryChange = locations.onQueryChange,
                onSelectBest = locations.onSelectBest,
                onSelectLocation = locations.onSelectLocation,
            )
        }
    }
}
