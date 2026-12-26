package ru.ozero.app.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal enum class OnboardingPage { Language, Intro, Backup, Permissions }

@Composable
internal fun SharedOnboardingPager(
    pageIndex: Int,
    enabled: Boolean,
    skipLabel: String,
    nextLabel: String,
    finishLabel: String,
    onSkip: () -> Unit,
    onNext: () -> Unit,
    onFinish: () -> Unit,
    message: @Composable () -> Unit = {},
    page: @Composable (OnboardingPage) -> Unit,
) {
    val pager = rememberPagerState(initialPage = pageIndex, pageCount = { OnboardingPage.entries.size })
    LaunchedEffect(pageIndex) {
        if (kotlin.math.abs(pager.currentPage - pageIndex) > 1) {
            pager.scrollToPage(pageIndex)
        } else if (pager.currentPage != pageIndex) {
            pager.animateScrollToPage(pageIndex)
        }
    }
    Scaffold(modifier = Modifier.testTag("onboarding")) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            HorizontalPager(
                state = pager,
                userScrollEnabled = false,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) { page(OnboardingPage.entries[it]) }
            message()
            OnboardingNavigation(
                finish = pageIndex == OnboardingPage.entries.lastIndex,
                skipLabel = skipLabel,
                nextLabel = nextLabel,
                finishLabel = finishLabel,
                enabled = enabled && !pager.isScrollInProgress,
                onSkip = onSkip,
                onNext = onNext,
                onFinish = onFinish,
            )
        }
    }
}

@Composable
internal fun OnboardingNavigation(
    finish: Boolean,
    skipLabel: String,
    nextLabel: String,
    finishLabel: String,
    enabled: Boolean,
    onSkip: () -> Unit,
    onNext: () -> Unit,
    onFinish: () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val compact = maxWidth < 360.dp || LocalDensity.current.fontScale > 1f
        val skipButton: @Composable (Modifier) -> Unit = { buttonModifier ->
            OutlinedButton(
                onClick = onSkip,
                enabled = enabled,
                modifier = buttonModifier.testTag("onboarding_skip"),
            ) {
                Text(skipLabel)
            }
        }
        val actionButton: @Composable (Modifier) -> Unit = { buttonModifier ->
            if (!finish) {
                Button(
                    onClick = onNext,
                    enabled = enabled,
                    modifier = buttonModifier.testTag("onboarding_next"),
                ) {
                    Text(nextLabel)
                }
            } else {
                Button(
                    onClick = onFinish,
                    enabled = enabled,
                    modifier = buttonModifier.testTag("onboarding_finish"),
                ) {
                    Text(finishLabel)
                }
            }
        }
        if (compact) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                skipButton(Modifier.fillMaxWidth())
                actionButton(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                skipButton(Modifier.weight(1f))
                actionButton(Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun OnboardingLanguage(
    title: String,
    description: String,
    locales: List<Pair<String?, String>>,
    currentTag: String?,
    onSelect: (String?) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(16.dp))
        locales.forEach { (tag, label) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = currentTag == tag,
                        onClick = { onSelect(tag) },
                        role = Role.RadioButton,
                    )
                    .padding(vertical = 8.dp)
                    .testTag("onboarding_locale_${tag ?: "system"}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = currentTag == tag,
                    onClick = { onSelect(tag) },
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
    }
}

@Composable
internal fun SetupExplanation(title: String, description: String) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        if (LocalDensity.current.fontScale <= 1f && maxHeight >= 520.dp && maxWidth >= 360.dp) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                StaticPageContent(title, description)
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                StaticPageContent(title, description)
            }
        }
    }
}

@Composable
private fun StaticPageContent(title: String, description: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(top = 16.dp),
        )
    }
}
