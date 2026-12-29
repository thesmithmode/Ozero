package ru.ozero.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.desktopSubscriptionRefreshError

/** Only resource names and public counters survive the operation, never an archive or exception. */
internal data class DesktopMessagePart(
    val key: String,
    val count: Int? = null,
    val labels: List<String> = emptyList(),
) {
    fun render(tag: String): String = when {
        count != null -> DesktopStrings.get(key, tag, count)
        labels.isNotEmpty() -> DesktopStrings.get(key, tag, labels.joinToString { DesktopStrings.get(it, tag) })
        else -> DesktopStrings.get(key, tag)
    }
}

internal data class DesktopMessageParts(val parts: List<DesktopMessagePart>, val separator: String = " ") {
    fun render(tag: String): String = parts.joinToString(separator) { it.render(tag) }
}

/** Keeps resource arguments until display so an open screen follows language changes. */
internal class DesktopLocalizedMessageState(
    initialValue: String? = null,
    private val language: () -> String?,
) : ReadWriteProperty<Any?, String?> {
    private sealed interface Message {
        data class Plain(val text: String?) : Message
        data class Resource(val key: String, val arguments: List<Any>) : Message
        data class SubscriptionError(val code: String) : Message
        data class Parts(val content: DesktopMessageParts) : Message
        data class Startup(val notice: DesktopStartupNotice) : Message
    }

    private var message: Message by mutableStateOf(Message.Plain(initialValue))

    var value: String?
        get() = when (val current = message) {
            is Message.Startup -> current.notice.render(DesktopStrings.resolveTag(language()))
            is Message.Parts -> current.content.render(DesktopStrings.resolveTag(language()))
            is Message.Plain -> current.text?.let { DesktopUiText.render(it, DesktopStrings.resolveTag(language())) }
            is Message.Resource -> DesktopStrings.get(
                current.key, DesktopStrings.resolveTag(language()), *current.arguments.toTypedArray(),
            )
            is Message.SubscriptionError -> {
                val tag = DesktopStrings.resolveTag(language())
                desktopSubscriptionRefreshError(current.code, tag)
            }
        }
        set(value) { message = Message.Plain(value) }

    fun setResource(key: String, vararg arguments: Any) {
        message = Message.Resource(key, arguments.toList())
    }

    fun setStartup(notice: DesktopStartupNotice?) {
        message = if (notice == null) Message.Plain(null) else Message.Startup(notice)
    }

    fun clearResource(key: String) {
        if ((message as? Message.Resource)?.key == key) value = null
    }

    fun setParts(content: DesktopMessageParts) {
        message = Message.Parts(content)
    }

    fun setSubscriptionError(code: String) {
        message = Message.SubscriptionError(code)
    }

    override fun getValue(thisRef: Any?, property: KProperty<*>): String? = value

    override fun setValue(thisRef: Any?, property: KProperty<*>, value: String?) {
        this.value = value
    }
}
