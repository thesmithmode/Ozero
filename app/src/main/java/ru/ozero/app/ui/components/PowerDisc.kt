@file:Suppress("MatchingDeclarationName")

package ru.ozero.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import ru.ozero.app.R

@Composable
fun PowerDisc(
    state: PowerDiscState,
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    diameterDp: Int = POWER_DISC_DIAMETER_DP,
) {
    HomePowerDisc(
        power = HomePowerControl(
            state = state,
            onClick = onClick,
            description = contentDescription,
            logo = painterResource(R.drawable.ozero_logo_white),
        ),
        diameter = diameterDp.dp,
        modifier = modifier,
    )
}

private const val POWER_DISC_DIAMETER_DP: Int = 256
