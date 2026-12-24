package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

private object FptnLinks {
    const val BOT = "https://t.me/fptn_bot"
}

internal data class FptnTokenLabels(
    val title: String,
    val description: String,
    val hint: String,
    val save: String,
    val edit: String,
    val botHint: String,
)

@Composable
internal fun FptnAboutCard(description: String) {
    FptnCard(testTag = "fptn_about_card") {
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun FptnTokenCard(
    tokenDraft: String,
    error: String?,
    labels: FptnTokenLabels,
    tokenEditing: Boolean,
    tokenSaving: Boolean,
    onDraftChange: (String) -> Unit,
    onEdit: () -> Unit,
    onSave: () -> Unit,
    maskDraft: Boolean = false,
) {
    val uriHandler = LocalUriHandler.current
    FptnCard(testTag = "fptn_token_card") {
        FptnCardHeader(icon = Icons.Filled.Refresh, title = labels.title)
        Text(
            text = labels.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        OutlinedTextField(
            value = tokenDraft,
            onValueChange = onDraftChange,
            label = { Text(labels.hint) },
            enabled = tokenEditing && !tokenSaving,
            visualTransformation = if (tokenEditing && !maskDraft) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            isError = error != null,
            supportingText = if (error != null) {
                { Text(error) }
            } else {
                null
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
                .testTag("fptn_token_field"),
            singleLine = true,
        )
        if (tokenEditing) {
            TextButton(
                onClick = onSave,
                enabled = !tokenSaving && (!maskDraft || tokenDraft.isNotBlank()),
                modifier = Modifier.fillMaxWidth().testTag("fptn_token_save"),
            ) {
                Text(labels.save)
            }
        } else {
            TextButton(
                onClick = onEdit,
                enabled = !tokenSaving,
                modifier = Modifier.fillMaxWidth().testTag("fptn_token_edit"),
            ) {
                Text(labels.edit)
            }
        }
        val botHint = labels.botHint
        val linkSpan = SpanStyle(
            color = MaterialTheme.colorScheme.primary,
            textDecoration = TextDecoration.Underline,
        )
        Text(
            text = buildAnnotatedString {
                val linkText = "t.me/fptn_bot"
                val idx = botHint.indexOf(linkText)
                if (idx >= 0) {
                    append(botHint.substring(0, idx))
                    withStyle(linkSpan) { append(linkText) }
                    if (idx + linkText.length < botHint.length) {
                        append(botHint.substring(idx + linkText.length))
                    }
                } else {
                    withStyle(linkSpan) { append(botHint) }
                }
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier
                .padding(top = 4.dp)
                .clickable { uriHandler.openUri(FptnLinks.BOT) }
                .testTag("fptn_bot_hint"),
        )
    }
}

@Composable
internal fun FptnCard(
    testTag: String,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val baseModifier = Modifier.fillMaxWidth().testTag(testTag)
    val clickModifier = if (onClick != null) baseModifier.clickable(onClick = onClick) else baseModifier
    Card(
        modifier = clickModifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
internal fun FptnCardHeader(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}
