package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal data class SettingsOverviewLink(
    val title: String,
    val summary: String,
    val onClick: () -> Unit,
    val tag: String? = null,
)

internal data class SettingsOverviewLinks(
    val history: SettingsOverviewLink,
    val backup: SettingsOverviewLink,
    val language: SettingsOverviewLink,
    val logs: SettingsOverviewLink,
    val about: SettingsOverviewLink,
    val aboutHeading: String,
    val aboutHeadingTag: String? = null,
)

@Composable
internal fun SettingsOverviewLinksContent(links: SettingsOverviewLinks) {
    OverviewLink(links.history)
    SectionDivider()
    OverviewLink(links.backup)
    SectionDivider()
    OverviewLink(links.language)
    SectionDivider()
    OutlinedButton(
        onClick = links.logs.onClick,
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth()
            .then(links.logs.tag?.let { Modifier.testTag(it) } ?: Modifier),
    ) { Text(links.logs.title) }
    SectionDivider()
    SectionHeader(links.aboutHeading, links.aboutHeadingTag)
    OverviewLink(links.about)
}

@Composable
private fun OverviewLink(link: SettingsOverviewLink) {
    NavRow(link.title, link.summary, tag = link.tag, onClick = link.onClick)
}
