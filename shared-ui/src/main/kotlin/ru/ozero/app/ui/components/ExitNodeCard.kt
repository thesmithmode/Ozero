package ru.ozero.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.LocalCountryFlagFont
import ru.ozero.app.ui.theme.OzeroPalette

@Composable
internal fun ExitNodeCard(
    title: String,
    modifier: Modifier = Modifier,
    peerTitle: String? = null,
    peers: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.GlassFill),
        shape = RoundedCornerShape(20.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroPalette.Text3,
                )
                content()
            }
            if (peerTitle != null) {
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = peerTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = OzeroPalette.Text3,
                    )
                    peers()
                }
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun ExitNodeValue(ip: String, country: String?, city: String?, flag: String?, unknown: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (flag != null) {
            Text(text = flag, style = MaterialTheme.typography.titleMedium, fontFamily = LocalCountryFlagFont.current)
        }
        Text(
            text = ip.ifBlank { country?.takeIf(String::isNotBlank) ?: unknown },
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = OzeroPalette.Text,
        )
    }
    if (ip.isNotBlank()) {
        Text(
            text = listOfNotNull(city, country ?: unknown).joinToString(", "),
            style = MaterialTheme.typography.bodySmall,
            color = OzeroPalette.Text3,
        )
    }
}
