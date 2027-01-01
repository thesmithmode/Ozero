package ru.ozero.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

fun isCompactHomeLayout(width: Dp, height: Dp, fontScale: Float): Boolean =
    width < 360.dp || height < 720.dp || fontScale > 1f

data class HomePowerControl(
    val state: PowerDiscState,
    val description: String,
    val logo: Painter,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

data class HomeDock(
    val tabs: List<DockTab>,
    val activeTabId: String,
    val onTabSelected: (String) -> Unit,
)

@Composable
fun HomeDockContent(dock: HomeDock, compact: Boolean) {
    BottomDock(
        tabs = dock.tabs,
        activeTabId = dock.activeTabId,
        onTabSelected = dock.onTabSelected,
        adaptiveLabels = compact,
        modifier = Modifier.fillMaxWidth().padding(
            horizontal = 16.dp,
            vertical = if (compact) 4.dp else 0.dp,
        ),
    )
}

/** Shared home composition; platform adapters supply state and system actions. */
@Composable
internal fun SharedHomeScreen(
    modifier: Modifier = Modifier,
    scrollState: ScrollState,
    status: HomeConnectionStatusModel,
    power: HomePowerControl,
    cards: HomeCardsModel,
    dock: HomeDock?,
    engineSliderVisible: Boolean = false,
    engineSelector: @Composable (Boolean) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val compact = isCompactHomeLayout(maxWidth, maxHeight, LocalDensity.current.fontScale)
        if (compact) {
            CompactHomeLayout(scrollState, status, power, cards, dock, engineSelector)
        } else {
            RegularHomeLayout(scrollState, status, power, cards, dock, engineSliderVisible, engineSelector)
        }
    }
}

@Composable
private fun CompactHomeLayout(
    scrollState: ScrollState,
    status: HomeConnectionStatusModel,
    power: HomePowerControl,
    cards: HomeCardsModel,
    dock: HomeDock?,
    engineSelector: @Composable (Boolean) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(scrollState).padding(top = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HomeConnectionStatus(status, compact = true)
            HomePowerPlacement(power, compact = true)
            HomeCards(cards, compact = true)
            engineSelector(true)
        }
        if (dock != null) HomeDockContent(dock, compact = true)
    }
}

@Composable
private fun RegularHomeLayout(
    scrollState: ScrollState,
    status: HomeConnectionStatusModel,
    power: HomePowerControl,
    cards: HomeCardsModel,
    dock: HomeDock?,
    engineSliderVisible: Boolean,
    engineSelector: @Composable (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(scrollState).heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Spacer(modifier = Modifier.height(16.dp))
                HomeConnectionStatus(status, compact = false)
                HomePowerPlacement(power, compact = false)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HomeCards(cards, compact = false)
                    engineSelector(false)
                }
            }
        }
        Spacer(Modifier.height(if (engineSliderVisible) 2.dp else 8.dp))
        if (dock != null) HomeDockContent(dock, compact = false)
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun HomeCards(cards: HomeCardsModel, compact: Boolean) {
    HomeStatusCards(
        killswitchText = cards.killswitchText,
        stagnationText = cards.stagnationText,
        degradedText = cards.degradedText,
        degradedHint = cards.degradedHint,
        ip = cards.ip,
        proxy = cards.proxy,
        onCopyProxy = cards.onCopyProxy,
        traffic = cards.traffic,
        compact = compact,
    )
}

@Composable
private fun HomePowerPlacement(power: HomePowerControl, compact: Boolean) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        HomePowerDisc(power, diameter = if (compact) 204.dp else 256.dp)
    }
}

@Composable
fun HomePowerDisc(power: HomePowerControl, diameter: Dp, modifier: Modifier = Modifier) {
    SharedPowerDisc(
        state = power.state,
        onClick = power.onClick,
        contentDescription = power.description,
        diameter = diameter,
        modifier = modifier,
        enabled = power.enabled,
    ) { logoModifier ->
        Image(
            painter = power.logo,
            contentDescription = null,
            modifier = logoModifier,
            contentScale = ContentScale.Fit,
        )
    }
}
