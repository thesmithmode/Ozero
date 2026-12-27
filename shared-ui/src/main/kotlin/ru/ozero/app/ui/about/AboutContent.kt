package ru.ozero.app.ui.about

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.common.SharedLeafScreen

@Composable
internal fun SharedAboutScreen(
    title: String,
    version: String,
    channel: String,
    onBack: () -> Unit,
    openChannel: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onVersionClick: (() -> Unit)? = null,
    details: @Composable () -> Unit = {},
) {
    SharedLeafScreen(title, onBack, modifier.testTag("about")) { padding ->
        AboutContent(
            version = version,
            channel = channel,
            openChannel = openChannel,
            modifier = Modifier.padding(padding),
            enabled = enabled,
            onVersionClick = onVersionClick,
            details = details,
        )
    }
}

@Composable
internal fun AboutContent(
    version: String,
    channel: String,
    openChannel: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onVersionClick: (() -> Unit)? = null,
    details: @Composable () -> Unit = {},
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = version,
            modifier = if (onVersionClick == null) {
                Modifier
            } else {
                Modifier.testTag("about_version").clickable(onClick = onVersionClick)
            },
            style = MaterialTheme.typography.titleMedium,
        )
        Row(
            modifier = Modifier.testTag("about_telegram"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (enabled) TELEGRAM_BRAND_COLOR else Color.Gray)
                    .clickable(enabled = enabled, onClick = openChannel),
                contentAlignment = Alignment.Center,
            ) {
                TelegramLogo()
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text = channel,
                style = MaterialTheme.typography.bodyLarge.copy(
                    color = if (enabled) TELEGRAM_BRAND_COLOR else MaterialTheme.colorScheme.onSurfaceVariant,
                    textDecoration = TextDecoration.Underline,
                ),
                modifier = Modifier.clickable(enabled = enabled, onClick = openChannel),
            )
        }
        details()
    }
}

@Composable
private fun TelegramLogo() {
    val plane = remember {
        PathParser().parsePathString(
            "M9.78,18.65l0.28,-4.23l7.68,-6.92c0.34,-0.31 -0.07,-0.46 -0.52,-0.19L7.74,13.3 " +
                "3.64,12c-0.88,-0.25 -0.89,-0.86 0.2,-1.3l15.97,-6.16c0.73,-0.33 1.43,0.18 1.15,1.3" +
                "l-2.72,12.81c-0.19,0.91 -0.74,1.13 -1.5,0.71L12.6,16.3l-1.99,1.93c-0.23,0.23 -0.42,0.42 -0.83,0.42z",
        ).toPath()
    }
    Canvas(Modifier.size(22.dp)) {
        val factor = size.width / 24f
        scale(factor, pivot = Offset.Zero) { drawPath(plane, Color.White) }
    }
}

internal const val TELEGRAM_URL = "https://t.me/vpn_ozero"
private val TELEGRAM_BRAND_COLOR = Color(0xFF2AABEE)
