package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreenFrame(
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    loading: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        modifier = modifier.testTag(SettingsTestTags.SCREEN),
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag(SettingsTestTags.BACK)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
                    }
                },
            )
        },
    ) { padding ->
        if (loading) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.testTag(SettingsTestTags.LOADING))
            }
        } else {
            content(padding)
        }
    }
}

@Composable
internal fun SettingsScreenRenderer(
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    model: SettingsOverviewModel?,
    scrollState: LazyListState,
    modifier: Modifier = Modifier,
    scrollModifier: Modifier = Modifier,
    securityBanner: @Composable () -> Unit = {},
) {
    SettingsScreenFrame(title, backLabel, onBack, model == null, modifier) { padding ->
        if (model != null) {
            SettingsOverviewContent(
                model = model,
                scrollState = scrollState,
                modifier = scrollModifier.padding(padding),
                securityBanner = securityBanner,
            )
        }
    }
}
