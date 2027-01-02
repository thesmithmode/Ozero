package ru.ozero.app.ui.settings

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.IOException

object LocaleApplier {

    private const val TAG = "LocaleApplier"

    private val platformUpdates = Mutex()

    val SUPPORTED_TAGS: List<String> = listOf(
        "",
        "ru",
        "en",
        "zh-CN",
        "es",
        "ar",
        "fr",
        "hi",
        "pt",
        "de",
        "ja",
    )

    internal suspend fun select(repository: SettingsRepository, tag: String?) {
        val choice = tag?.takeUnless(String::isBlank)
        repository.setUiLocaleTag(choice)
        reconcile(choice, { readManualLocale(repository) }) { apply(choice) }
    }

    private suspend fun readManualLocale(repository: SettingsRepository): String? =
        try {
            repository.settings.first().uiLocaleTag
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            repository.settings.first().uiLocaleTag
        }

    internal suspend fun restore(context: Context, tag: String, current: suspend () -> String?) {
        if (tag.isBlank() || tag !in SUPPORTED_TAGS) return
        reconcile(tag, current) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
            } else {
                setCompat(tag)
            }
        }
    }

    private suspend fun reconcile(requested: String?, current: suspend () -> String?, apply: () -> Unit) {
        platformUpdates.withLock {
            val committed = current()
            currentCoroutineContext().ensureActive()
            if (committed == requested) apply()
        }
    }

    fun apply(localeTag: String?) {
        runCatching { setCompat(localeTag) }
            .onFailure { PersistentLoggers.warn(TAG, "setApplicationLocales failed: ${it.message}") }
    }

    private fun setCompat(localeTag: String?) {
        val locales = if (localeTag.isNullOrBlank()) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(localeTag)
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }
}
