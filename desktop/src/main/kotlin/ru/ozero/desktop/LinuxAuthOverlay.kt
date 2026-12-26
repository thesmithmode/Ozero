package ru.ozero.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.vpn.linux.LinuxAuthPrompt

internal val LocalLinuxAuthPrompt = staticCompositionLocalOf<LinuxAuthPrompt?> { null }

@Composable
internal fun LinuxAuthOverlay(request: LinuxAuthPrompt) {
    LinuxAuthOverlayContent(
        prompt = request.prompt,
        identityCaption = request.identityCaption,
        echo = request.echo,
        retryNotice = request.retryNotice,
        confirmLabel = request.confirmLabel,
        onCancel = request::cancel,
        onSubmit = request::submit,
    )
}

@Composable
internal fun LinuxAuthOverlayContent(
    prompt: String,
    identityCaption: String?,
    echo: Boolean,
    onCancel: () -> Unit,
    onSubmit: (CharArray) -> Unit,
    retryNotice: String? = null,
    confirmLabel: String = "Authorize and remember",
) {
    var answer by remember { mutableStateOf("") }
    var completed by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val interaction = remember { MutableInteractionSource() }
    fun cancel() {
        if (completed) return
        completed = true
        answer = ""
        onCancel()
    }
    fun submit() {
        if (completed || answer.isEmpty()) return
        completed = true
        val secret = answer.toCharArray()
        answer = ""
        try {
            onSubmit(secret)
        } finally {
            secret.fill('\u0000')
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    DisposableEffect(Unit) { onDispose { answer = "" } }
    Box(
        modifier = Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = 0.6f))
            .clickable(interactionSource = interaction, indication = null) { }
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown) {
                    when (it.key) {
                        Key.Escape -> {
                            cancel()
                            true
                        }
                        Key.Enter, Key.NumPadEnter -> {
                            submit()
                            true
                        }
                        Key.Tab -> true
                        else -> false
                    }
                } else {
                    false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(modifier = Modifier.fillMaxWidth().padding(24.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                identityCaption?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                retryNotice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text(prompt)
                OutlinedTextField(
                    value = answer,
                    onValueChange = { if (!completed) answer = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    singleLine = true,
                    visualTransformation = if (echo) VisualTransformation.None else PasswordVisualTransformation(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = ::cancel, enabled = !completed) { Text(desktopString("singbox_cancel")) }
                    Button(onClick = ::submit, enabled = !completed && answer.isNotEmpty()) { Text(confirmLabel) }
                }
            }
        }
    }
}
