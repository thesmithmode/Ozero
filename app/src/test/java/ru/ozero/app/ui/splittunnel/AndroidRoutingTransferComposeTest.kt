package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingTransferComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun transferUsesSelectedLanguageForFieldsErrorsAndDialogs() {
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(RoutingConfig(), true, languageTag = "en") {}
                }
            }
        }
        compose.onNodeWithText("Import").performScrollTo().performClick()
        compose.onNodeWithText("Paste rules JSON").performScrollTo().performTextReplacement("oops")
        compose.onNodeWithText("Check import").performScrollTo().performClick()
        compose.onNodeWithText("Invalid or unsupported JSON format.").performScrollTo().assertExists()
        compose.onNodeWithText("Export").performScrollTo().performClick()
        compose.onNodeWithText("Show rules JSON?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test
    fun rejectedOversizePasteKeepsThePolicyAndRequiresAValidReplacementBeforeImport() {
        val current = RoutingConfig()
        val next = current.copy(dnsProvider = DnsProvider.QUAD9)
        val imports = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(current, true) { imports += it }
                }
            }
        }
        compose.onNodeWithText("Импорт").performScrollTo().performClick()
        val input = compose.onNodeWithText("Вставьте JSON правил")
        val limit = RoutingConfigCodec.MAX_JSON_BYTES
        for (oversized in listOf(" ".repeat(limit + 1), "я".repeat(limit / 2 + 1))) {
            input.performScrollTo().performTextReplacement("{}")
            input.performTextReplacement(oversized)
            compose.onNodeWithText("JSON превышает допустимый размер.").performScrollTo().assertExists()
            val fields = input.performScrollTo().fetchSemanticsNode().config
            assertEquals("{}", fields[SemanticsProperties.EditableText].text)
            compose.onNodeWithText("Проверить импорт").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("Заменить текущую политику?").assertDoesNotExist()
        }
        compose.runOnIdle { assertEquals(emptyList<RoutingConfig>(), imports) }
        input.performScrollTo().performTextReplacement(RoutingConfigCodec.toJson(next))
        compose.onNodeWithText("JSON превышает допустимый размер.").assertDoesNotExist()
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle { assertEquals(listOf(next), imports) }
    }

    @Test
    fun exportFailureDoesNotExposeJsonAndChangingPolicyAllowsRetry() {
        val config = mutableStateOf(RoutingConfig(finalAction = RoutingGroupAction.engine("masterdns")))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(config.value, true) { config.value = it }
                }
            }
        }
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать").performClick()
        compose.onNodeWithText("Не удалось подготовить экспорт.").performScrollTo().assertExists()
        compose.onNodeWithText("Скрыть экспорт").assertDoesNotExist()
        compose.runOnIdle { config.value = RoutingConfig() }
        compose.onNodeWithText("Не удалось подготовить экспорт.").assertDoesNotExist()
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать").performClick()
        compose.onNodeWithText("Скрыть экспорт").performScrollTo().assertExists()
    }

    @Test
    fun failedExportDoesNotFollowANewImportOrReturnAfterEditingIsLocked() {
        val broken = RoutingConfig(finalAction = RoutingGroupAction.engine("masterdns"))
        val enabled = mutableStateOf(true)
        val imports = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(broken, enabled.value) { imports += it }
                }
            }
        }
        val failed = compose.onNodeWithText("Не удалось подготовить экспорт.")
        fun failExport() {
            compose.onNodeWithText("Экспорт").performScrollTo().performClick()
            compose.onNodeWithText("Показать").performClick()
            failed.performScrollTo().assertExists()
        }

        failExport()
        compose.onNodeWithText("Импорт").performScrollTo().performClick()
        compose.onNodeWithText("Вставьте JSON правил").performScrollTo().assertExists()
        failed.assertDoesNotExist()
        failExport()
        compose.runOnIdle { enabled.value = false }
        failed.assertDoesNotExist()
        compose.onNodeWithText("Экспорт").assertIsNotEnabled()
        compose.runOnIdle { enabled.value = true }
        failed.assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<RoutingConfig>(), imports) }
    }

    @Test
    fun unsupportedDesktopPolicyIsExplainedWithoutReplacingAndroidSettings() {
        val initial = RoutingConfig()
        val desktop = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "desktop", "Desktop", false, RoutingGroupAction.engine("warp"),
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
        )
        val config = mutableStateOf(initial)
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(config.value, true) { config.value = it }
                }
            }
        }
        compose.onNodeWithText("Импорт").performScrollTo().performClick()
        compose.onNodeWithText("Вставьте JSON правил").performScrollTo()
            .performTextInput(RoutingConfigCodec.toJson(desktop))
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText(
            "Политика содержит неподдерживаемый движок или настольные условия. " +
                "Правила по пакетам требуют Android 10 или новее.",
        ).performScrollTo().assertExists()
        compose.onNodeWithText("Заменить текущую политику?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(initial, config.value) }
        compose.onNodeWithText("Вставьте JSON правил").performScrollTo().performTextClearance()
        compose.onNodeWithText("Вставьте JSON правил").performTextInput(RoutingConfigCodec.toJson(initial))
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle { assertEquals(initial, config.value) }
    }

    @Test
    fun importCannotOverwritePolicyChangedWhileConfirmationIsOpen() {
        val initial = RoutingConfig()
        val imported = initial.copy(dnsProvider = DnsProvider.QUAD9)
        val changed = initial.copy(dnsProvider = DnsProvider.GOOGLE)
        val config = mutableStateOf(initial)
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(config.value, true) { config.value = it }
                }
            }
        }
        compose.onNodeWithText("Импорт").performClick()
        compose.onNodeWithText("Вставьте JSON правил").performTextInput(RoutingConfigCodec.toJson(imported))
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.runOnIdle { config.value = changed }
        compose.onNodeWithText("Заменить").assertIsNotEnabled()
        compose.onNodeWithText("Отмена").performClick()
        compose.runOnIdle { assertEquals(changed, config.value) }
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle { assertEquals(imported, config.value) }
    }

    @Test
    fun importRequiresValidationAndConfirmationAndExportRequiresAcknowledgement() {
        val initial = RoutingConfig()
        val next = initial.copy(dnsProvider = DnsProvider.QUAD9)
        val config = mutableStateOf(initial)
        val enabled = mutableStateOf(true)
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(config.value, enabled.value) { config.value = it }
                }
            }
        }
        compose.onNodeWithText("Импорт").performScrollTo().performClick()
        compose.onNodeWithText("Проверить импорт").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Вставьте JSON правил").performScrollTo().performTextInput("{broken")
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Некорректный или неподдерживаемый формат JSON.").performScrollTo()
        compose.onNodeWithText("Вставьте JSON правил").performScrollTo().performTextClearance()
        compose.onNodeWithText("Вставьте JSON правил").performTextInput(RoutingConfigCodec.toJson(next))
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить текущую политику?").assertExists()
        compose.runOnIdle { assertEquals(initial, config.value) }
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle { assertEquals(next, config.value) }
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать JSON правил?").assertExists()
        compose.onNodeWithText("Отмена").performClick()
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать").performClick()
        compose.onNodeWithText("Скрыть экспорт").performScrollTo()
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText("Скрыть экспорт").assertDoesNotExist()
        compose.onNodeWithText("Импорт").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun disablingEditingClosesPendingImportAndPolicyChangeHidesExport() {
        val config = mutableStateOf(RoutingConfig())
        val enabled = mutableStateOf(true)
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(config.value, enabled.value) { config.value = it }
                }
            }
        }
        compose.onNodeWithText("Импорт").performClick()
        compose.onNodeWithText("Вставьте JSON правил").performTextInput(RoutingConfigCodec.toJson(config.value))
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить текущую политику?").assertExists()
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText("Заменить текущую политику?").assertDoesNotExist()
        compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()
        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать").performClick()
        compose.onNodeWithText("Скрыть экспорт").performScrollTo().assertExists()
        compose.runOnIdle { config.value = config.value.copy(dnsProvider = DnsProvider.GOOGLE) }
        compose.onNodeWithText("Скрыть экспорт").assertDoesNotExist()
    }

    @Test
    fun closingImportClearsInputAndExportReplacesTheOpenEditor() {
        val config = mutableStateOf<RoutingConfig?>(RoutingConfig())
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(config.value, true) { config.value = it }
                }
            }
        }
        compose.onNodeWithText("Импорт").performClick()
        compose.onNodeWithText("Вставьте JSON правил").performTextInput("{broken")
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Некорректный или неподдерживаемый формат JSON.").performScrollTo().assertExists()
        compose.onNodeWithText("Закрыть").performScrollTo().performClick()
        compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()
        compose.onNodeWithText("Импорт").performScrollTo().performClick()
        compose.onNodeWithText("Проверить импорт").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Некорректный или неподдерживаемый формат JSON.").assertDoesNotExist()
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать").performClick()
        compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()
        compose.onNodeWithText("Скрыть экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Скрыть экспорт").assertDoesNotExist()
        compose.runOnIdle { config.value = null }
        compose.onNodeWithText("Экспорт").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun validImportCanRestoreMissingPolicyAndCancelledWarningDoesNotExposeExport() {
        val restored = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        val config = mutableStateOf<RoutingConfig?>(null)
        val enabled = mutableStateOf(true)
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(config.value, enabled.value) { config.value = it }
                }
            }
        }
        compose.onNodeWithText("Экспорт").assertIsNotEnabled()
        compose.onNodeWithText("Импорт").performClick()
        compose.onNodeWithText("Вставьте JSON правил").performTextInput(RoutingConfigCodec.toJson(restored))
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle { assertEquals(restored, config.value) }
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText("Показать JSON правил?").assertDoesNotExist()
        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithText("Скрыть экспорт").assertDoesNotExist()
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать").performClick()
        compose.onNodeWithText("Скрыть экспорт").performScrollTo().assertExists()
    }
}
