@file:Suppress("MatchingDeclarationName")

package ru.ozero.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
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
    SharedPowerDisc(
        state = state,
        onClick = onClick,
        contentDescription = contentDescription,
        diameter = diameterDp.dp,
        modifier = modifier,
    ) { logoModifier ->
        Image(
            painter = painterResource(R.drawable.ozero_logo_white),
            contentDescription = null,
            modifier = logoModifier,
            contentScale = ContentScale.Fit,
        )
    }
}

private const val POWER_DISC_DIAMETER_DP: Int = 256
