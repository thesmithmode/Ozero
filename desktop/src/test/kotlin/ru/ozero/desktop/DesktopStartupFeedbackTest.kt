package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.REALITY_VERIFICATION_FAILURE
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator.Result
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class DesktopStartupFeedbackTest : MainDesktopActionFixture() {
    @Test
    fun `the log retains the probe stage without endpoint credentials or user paths`() {
        val reason = "Сбой проверки DNS"
        assertEquals("Не удалось подключиться: $reason", startupLogMessage(Result.Exhausted(reason), "fallback"))
        val path = fixturePosixPath("profile.json")
        val detail = "$reason $path https://private.test/?token=secret"
        val log = startupLogMessage(Result.Exhausted(detail), "fallback")
        assertFalse(path in log)
        assertFalse("private" in log)
        assertFalse("secret" in log)
    }

    @Test
    fun `known verification failures and process codes remain distinct without accepting extra details`() {
        val reasons = mapOf(
            "Системный маршрут не проходит через туннель Ozero." to "The system route bypasses the Ozero tunnel.",
            "Системный DNS не работает через туннель Ozero." to "System DNS does not work through the Ozero tunnel.",
            "Проверочные HTTPS-серверы недоступны через этот движок." to
                "The HTTPS test servers are unreachable through this engine.",
            REALITY_VERIFICATION_FAILURE to "sing-box could not verify the REALITY server. " +
                "Refresh the subscription or check the server name (SNI), public key and Short ID.",
            "sing-box завершил работу при запуске (код завершения: 17). Подробности в журнале." to
                "sing-box exited during startup (exit code: 17). See the log for details.",
        )
        for ((ru, en) in reasons) {
            val notice = DesktopStartupNotice.reason(ru)
            assertEquals(en, notice.render("en"))
            assertEquals(ru, notice.render("ru"))
            assertEquals("Could not connect.", DesktopStartupNotice.reason("$ru /private/path").render("en"))
        }
    }

    @Test
    fun `the open home screen translates both chain errors including the failure prefix`() {
        with(desktop) {
            val errors = mapOf(
                "Обновите подписку: один из узлов цепочки больше недоступен." to
                    "Refresh the subscription. A chain node is no longer available.",
                "Не удалось собрать цепочку sing-box из выбранных профилей." to
                    "Could not build a sing-box chain from the selected profiles.",
                "Выберите sing-box вручную и отключите цепочку для локального прокси." to
                    "Select sing-box manually and disable chaining for the local proxy.",
            )
            for ((ru, en) in errors) {
                userPreferences = userPreferences.copy(languageTag = "en")
                finishDesktopConnect(Result.Exhausted(ru), null, "SINGBOX")
                assertEquals("Could not connect: $en", profileError)
                userPreferences = userPreferences.copy(languageTag = "ru")
                assertEquals("Не удалось подключиться: $ru", profileError)
            }
        }
    }

    @Test
    fun `raw details never become startup feedback even when appended to a known reason`() {
        val privateMessage =
            "Нет доступа в интернет. ${fixturePosixPath("profile.json")} https://private.test/?token=secret"
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "en")
            finishDesktopConnect(Result.Exhausted(privateMessage), null, "SINGBOX")
            assertEquals("Could not connect.", profileError)
            finishDesktopConnect(Result.Blocked("FPTN", privateMessage), null, "FPTN")
            assertEquals(
                "Could not confirm a safe connection result. Clear the current session before retrying.", profileError,
            )
            fptnConnectionErrorMessage.showEngineStartup(
                DesktopEngineStartOutcome.Failed(true, privateMessage), null, "diagnostic_fptn",
            )
            assertEquals(DesktopStrings.getExact("diagnostic_fptn", "en"), fptnConnectionError)
            fptnConnectionErrorMessage.showEngineStartup(null, IOException(privateMessage), "diagnostic_fptn")
            assertEquals(DesktopStrings.getExact("diagnostic_fptn", "en"), fptnConnectionError)
            byeDpiFailureMessage.showEngineStartup(
                DesktopEngineStartOutcome.Failed(true, privateMessage), null, "diagnostic_byedpi",
                capabilityReason = privateMessage,
            )
            assertEquals(DesktopStrings.getExact("diagnostic_byedpi", "en"), byeDpiFailure)
        }
    }

    @Test
    fun `each startup resource has its own translation in all supported languages`() {
        for (key in desktopStartupKeys) {
            val russian = DesktopStrings.getExact(key, "ru")
            for (tag in DesktopStrings.SUPPORTED_TAGS.filter { it.isNotBlank() && it != "ru" }) {
                val text = DesktopStrings.getExact(key, tag)
                assertFalse(text == russian, "$key $tag")
                assertEquals("%1\$s" in russian, "%1\$s" in text, "$key $tag")
            }
        }
    }
}
