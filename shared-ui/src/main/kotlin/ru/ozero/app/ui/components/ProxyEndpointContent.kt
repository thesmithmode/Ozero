package ru.ozero.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette

@Composable
fun ProxyEndpointContent(
    title: String,
    type: String,
    host: String,
    port: String,
    copyLabel: String,
    hint: String,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = OzeroPalette.GlassFill,
    textColor: Color = OzeroPalette.Text,
    hintColor: Color = OzeroPalette.Text3,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = textColor,
            )
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(text = type, style = MaterialTheme.typography.bodyMedium, color = textColor)
                    Text(text = host, style = MaterialTheme.typography.bodyMedium, color = textColor)
                    Text(text = port, style = MaterialTheme.typography.bodyMedium, color = textColor)
                }
                TextButton(onClick = onCopy) { Text(copyLabel) }
            }
            Text(text = hint, style = MaterialTheme.typography.bodySmall, color = hintColor)
        }
    }
}
