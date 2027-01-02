package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingTransferRecoveryComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun losingPolicyRevokesExportConsentEvenAfterRecovery() {
        val config = mutableStateOf<RoutingConfig?>(RoutingConfig())
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(config.value, true) {}
                }
            }
        }
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать JSON правил?").assertExists()
        compose.runOnIdle { config.value = null }
        compose.onNodeWithText("Показать JSON правил?").assertDoesNotExist()
        compose.onNodeWithText("Экспорт").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { config.value = RoutingConfig(dnsProvider = DnsProvider.QUAD9) }
        compose.onNodeWithText("Показать JSON правил?").assertDoesNotExist()
        compose.onNodeWithText("Скрыть экспорт").assertDoesNotExist()
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Показать").performClick()
        compose.onNodeWithText("Скрыть экспорт").assertExists()
    }

    @Test
    fun cancellingExportKeepsInvalidInputAndAllowsCorrectionAndImport() {
        val original = RoutingConfig()
        val replacement = original.copy(dnsProvider = DnsProvider.QUAD9)
        val writes = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(original, true) { writes += it }
                }
            }
        }
        compose.onNodeWithText("Импорт").performClick()
        val input = compose.onNodeWithText("Вставьте JSON правил")
        input.performTextReplacement("{broken")
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Некорректный или неподдерживаемый формат JSON.").assertExists()
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Отмена").performClick()
        input.performScrollTo().assertTextContains("{broken")
        compose.onNodeWithText("Некорректный или неподдерживаемый формат JSON.").assertExists()
        compose.onNodeWithText("Скрыть экспорт").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<RoutingConfig>(), writes) }
        input.performTextReplacement(RoutingConfigCodec.toJson(replacement))
        compose.onNodeWithText("Некорректный или неподдерживаемый формат JSON.").assertDoesNotExist()
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle { assertEquals(listOf(replacement), writes) }
    }

    @Test
    fun onlyTheStillOwnedImportFailureReopensItsText() {
        val original = RoutingConfig()
        val replacement = original.copy(dnsProvider = DnsProvider.QUAD9)
        val json = RoutingConfigCodec.toJson(replacement)
        val state = mutableStateOf(AndroidRoutingPolicyState(config = original, loaded = true))
        val editable = mutableStateOf(true)
        val writes = mutableListOf<RoutingConfig>()
        var attempt = 0L
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AndroidRoutingPolicyTransfer(
                        state.value.config,
                        editable.value,
                        writes = AndroidRoutingImportWrites(state.value, editable.value) { attempt },
                    ) {
                        writes += it
                        attempt++
                        state.value = state.value.copy(writeAttempt = attempt)
                    }
                }
            }
        }

        fun submitImport() {
            compose.onNodeWithText("Импорт").performScrollTo().performClick()
            compose.onNodeWithText("Вставьте JSON правил").performScrollTo().performTextReplacement(json)
            compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
            compose.onNodeWithText("Заменить").performClick()
        }
        fun finishWrite(id: Long, error: String?) = compose.runOnIdle {
            state.value = state.value.copy(lastWrite = AndroidRoutingWriteResult(id, error))
        }

        submitImport()
        finishWrite(1, "Не удалось сохранить правила.")
        compose.onNodeWithText("Вставьте JSON правил").performScrollTo().assertTextContains(json)
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle {
            assertEquals(listOf(replacement, replacement), writes)
            assertEquals(2L, attempt)
            attempt++
            state.value = state.value.copy(writeAttempt = attempt)
        }
        finishWrite(3, "Не удалось сохранить правила.")
        compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()
        finishWrite(2, "Не удалось сохранить правила.")
        compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()

        submitImport()
        compose.runOnIdle { editable.value = false }
        finishWrite(4, "Не удалось сохранить правила.")
        compose.runOnIdle { editable.value = true }
        compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()

        submitImport()
        finishWrite(5, null)
        compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()
        compose.runOnIdle { assertEquals(List(4) { replacement }, writes) }
    }

    @Test
    fun failedImportLeavesOriginalPolicyAndCanBeRetried() {
        val original = RoutingConfig()
        val replacement = original.copy(dnsProvider = DnsProvider.QUAD9)
        val state = mutableStateOf(AndroidRoutingPolicyState(config = original, loaded = true))
        val writes = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value, apps = emptyList(), editable = true,
                    onBack = {}, onChange = { writes += it }, onReset = {},
                )
            }
        }
        fun importReplacement() {
            compose.onNodeWithText("Импорт").performScrollTo().performClick()
            compose.onNodeWithText("Вставьте JSON правил").performScrollTo()
                .performTextReplacement(RoutingConfigCodec.toJson(replacement))
            compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
            compose.onNodeWithText("Заменить").performClick()
        }
        importReplacement()
        compose.runOnIdle {
            assertEquals(listOf(replacement), writes)
            state.value = state.value.copy(writeAttempt = 1, error = "Не удалось сохранить правила.")
        }
        compose.onNodeWithText("Не удалось сохранить правила.").assertExists()
        compose.onNodeWithTag("android_routing_add").performScrollTo().assertIsEnabled()
        compose.runOnIdle { assertEquals(original, state.value.config) }
        importReplacement()
        compose.runOnIdle {
            assertEquals(listOf(replacement, replacement), writes)
            state.value = state.value.copy(config = replacement, writeAttempt = 2, error = null)
        }
        compose.onNodeWithTag("android_routing_add").performScrollTo().assertIsEnabled()
        compose.runOnIdle { assertEquals(replacement, state.value.config) }
    }
}
