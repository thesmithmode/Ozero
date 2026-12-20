package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments

enum class DesktopByeDpiHostsMode { DISABLED, WHITELIST, BLACKLIST }

data class DesktopByeDpiSettings(
    val args: String = DEFAULT_ARGS,
    val hostsMode: DesktopByeDpiHostsMode = DesktopByeDpiHostsMode.DISABLED,
    val hosts: List<String> = emptyList(),
) {
    fun runtimeConfig(): String {
        val validatedArgs = ByeDpiDesktopArguments.parse(args)
            ?: throw IllegalArgumentException("Параметры ByeDPI содержат неподдерживаемые аргументы.")
        require(validatedArgs.joinToString(" ") == args.trim()) {
            "Параметры ByeDPI должны быть разделены пробелами без shell-кавычек."
        }
        val validatedHosts = validateHosts(hosts)
        require(hostsMode != DesktopByeDpiHostsMode.WHITELIST || validatedHosts.isNotEmpty()) {
            "Для списка разрешённых доменов укажите хотя бы один host."
        }
        return JSONObject()
            .put("args", validatedArgs.joinToString(" "))
            .put("socksPort", 0)
            .put("hostsMode", hostsMode.name)
            .put("hosts", JSONArray(validatedHosts))
            .toString()
    }

    companion object {
        const val DEFAULT_ARGS = "-Kt,h -o1 -e97 -An -Ku -a1 -An"
        const val MAX_HOSTS = 256
        const val MAX_FILE_BYTES = 65_536L

        fun validateHosts(hosts: List<String>): List<String> {
            require(hosts.size <= MAX_HOSTS) { "Слишком много записей hosts для ByeDPI." }
            val normalized = hosts.map { it.trim() }
            require(normalized.all(::isHostname)) { "Список hosts содержит некорректный домен." }
            return normalized.distinct()
        }

        private fun isHostname(host: String): Boolean =
            host.length in 1..253 &&
                !host.startsWith('.') &&
                !host.endsWith('.') &&
                host.split('.').all { label ->
                    label.length in 1..63 &&
                        !label.startsWith('-') &&
                        !label.endsWith('-') &&
                        label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
                }
    }
}

internal class DesktopByeDpiSettingsStore(
    file: Path = DesktopPaths.current.byeDpi(),
) {
    private val settingsFile = file.toAbsolutePath().normalize()
    private val directory = settingsFile.parent ?: throw IllegalArgumentException("Settings file needs a parent")

    fun load(): DesktopByeDpiSettings {
        validatePath()
        if (!Files.exists(settingsFile, LinkOption.NOFOLLOW_LINKS)) return DesktopByeDpiSettings()
        if (Files.size(settingsFile) >
            DesktopByeDpiSettings.MAX_FILE_BYTES
        ) {
            throw IOException("ByeDPI settings exceed size limit")
        }
        return try {
            val root = JSONObject(Files.readString(settingsFile, Charsets.UTF_8))
            require(root.keys().asSequence().toSet() == setOf("version", "args", "hostsMode", "hosts"))
            require(root.optInt("version", -1) == 1)
            val args = root.opt("args") as? String ?: throw IllegalArgumentException()
            val mode = DesktopByeDpiHostsMode.valueOf(root.optString("hostsMode"))
            val array = root.optJSONArray("hosts") ?: throw IllegalArgumentException()
            val hosts = (0 until array.length()).map { array.get(it) as? String ?: throw IllegalArgumentException() }
            DesktopByeDpiSettings(args, mode, DesktopByeDpiSettings.validateHosts(hosts)).also { it.runtimeConfig() }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("ByeDPI", "Read ByeDPI settings", failure)
            throw IOException("ByeDPI settings file is invalid")
        }
    }

    fun save(settings: DesktopByeDpiSettings) {
        settings.runtimeConfig()
        val contents = JSONObject()
            .put("version", 1)
            .put("args", settings.args)
            .put("hostsMode", settings.hostsMode.name)
            .put("hosts", JSONArray(DesktopByeDpiSettings.validateHosts(settings.hosts)))
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (contents.size > DesktopByeDpiSettings.MAX_FILE_BYTES) throw IOException("ByeDPI settings exceed size limit")
        synchronized(LOCK) {
            Files.createDirectories(directory)
            DesktopPrivateFiles.restrictDirectory(directory)
            validatePath()
            val temporary = DesktopPrivateFiles.temporary(directory, ".ozero-bydpi-", ".tmp")
            try {
                FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                    val buffer = ByteBuffer.wrap(contents)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
                try {
                    Files.move(
                        temporary,
                        settingsFile,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (failure: AtomicMoveNotSupportedException) {
                    throw IOException("Filesystem does not support atomic ByeDPI settings replacement", failure)
                }
                DesktopPrivateFiles.restrictFile(settingsFile)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    private fun validatePath() {
        if (Files.exists(settingsFile, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(settingsFile, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("ByeDPI settings path is not a regular file")
        }
    }

    private companion object {
        val LOCK = Any()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DesktopByeDpiSettingsEditor(
    settings: DesktopByeDpiSettings,
    error: String?,
    enabled: Boolean,
    onSave: (DesktopByeDpiSettings) -> Unit,
    modifier: Modifier = Modifier,
) {
    var args by remember(settings) { mutableStateOf(settings.args) }
    var hostsText by remember(settings) { mutableStateOf(settings.hosts.joinToString("\n")) }
    var mode by remember(settings) { mutableStateOf(settings.hostsMode) }
    var commandLineMode by remember(settings) {
        mutableStateOf(settings.args != DesktopByeDpiSettings.DEFAULT_ARGS)
    }
    val filterChanged = mode != settings.hostsMode || hostsText != settings.hosts.joinToString("\n")
    val argsChanged = args.trim() != settings.args
    val dirty = filterChanged || argsChanged
    var validationError by remember(settings) { mutableStateOf<String?>(null) }
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Параметры ByeDPI", style = MaterialTheme.typography.titleMedium)
        Text("Режим настройки", style = MaterialTheme.typography.titleSmall)
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth().testTag("byedpi_mode_segmented"),
        ) {
            listOf("Простой", "Командная строка").forEachIndexed { index, label ->
                val isCommandLine = index == 1
                val tag = if (isCommandLine) "byedpi_mode_cmd_segment" else "byedpi_mode_ui_segment"
                SegmentedButton(
                    selected = commandLineMode == isCommandLine,
                    enabled = enabled,
                    onClick = {
                        commandLineMode = isCommandLine
                        validationError = null
                    },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                    modifier = Modifier.testTag(tag),
                ) {
                    Text(label)
                }
            }
        }
        if (commandLineMode) {
            Text(
                "Поддерживаются только безопасные аргументы движка; listener и порт задаёт приложение.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                args,
                {
                    args = it
                    validationError = null
                },
                Modifier.fillMaxWidth().testTag("byedpi_args_field"),
                label = { Text("Параметры") },
                enabled = enabled,
                singleLine = true,
            )
        } else {
            Text(
                "Простой режим сохраняет текущие аргументы без изменений.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        HorizontalDivider()
        Text("Фильтр hosts", style = MaterialTheme.typography.titleSmall)
        Column(Modifier.selectableGroup()) {
            DesktopByeDpiHostsMode.entries.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = mode == option,
                            enabled = enabled,
                            role = Role.RadioButton,
                            onClick = {
                                mode = option
                                validationError = null
                            },
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = mode == option, onClick = null, enabled = enabled)
                    Text(
                        when (option) {
                            DesktopByeDpiHostsMode.DISABLED -> "Выключен"
                            DesktopByeDpiHostsMode.WHITELIST -> "Только указанные домены"
                            DesktopByeDpiHostsMode.BLACKLIST -> "Исключить указанные домены"
                        },
                        modifier = Modifier.padding(start = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        OutlinedTextField(
            hostsText,
            {
                hostsText = it
                validationError = null
            },
            Modifier.fillMaxWidth(),
            label = { Text("Домены, по одному на строку") },
            enabled = enabled, minLines = 3,
        )
        (validationError ?: error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (dirty) {
            Text(
                if (!commandLineMode && argsChanged) "Изменения командной строки сохраняются только в её режиме."
                else "Есть несохранённые изменения",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                modifier = Modifier.testTag("byedpi_reset_btn"),
                enabled = enabled && dirty,
                onClick = {
                    args = settings.args
                    hostsText = settings.hosts.joinToString("\n")
                    mode = settings.hostsMode
                    validationError = null
                },
            ) { Text("Сброс") }
            Button(modifier = Modifier.weight(1f).testTag("byedpi_save_btn"), onClick = {
                runCatching {
                    val candidate =
                        DesktopByeDpiSettings(
                            if (commandLineMode) args.trim() else settings.args,
                            mode,
                            hostsText.lineSequence().map(String::trim).filter(String::isNotEmpty).toList(),
                        )
                    candidate.runtimeConfig()
                    candidate
                }.onSuccess {
                    validationError = null
                    onSave(it)
                }.onFailure { validationError = it.message ?: "Параметры ByeDPI некорректны." }
            }, enabled = enabled && (filterChanged || (commandLineMode && argsChanged) || error != null)) {
                Text("Сохранить параметры")
            }
        }
    }
}
