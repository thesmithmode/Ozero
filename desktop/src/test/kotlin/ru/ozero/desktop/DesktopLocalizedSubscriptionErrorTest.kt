package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class DesktopLocalizedSubscriptionErrorTest {
    @Test
    fun `subscription errors retain their type across language changes and hide unknown details`() {
        var language = "ru"
        val message = DesktopLocalizedMessageState { language }
        val expected = mapOf(
            "ru" to ("Ошибка обновления: сервер вернул ошибку HTTP" to "Ошибка обновления: неизвестная ошибка"),
            "en" to ("Refresh error: server returned an HTTP error" to "Refresh error: unknown error"),
            "zh-CN" to ("刷新错误：服务器返回 HTTP 错误" to "刷新错误：未知错误"),
            "es" to (
                "Error al actualizar: el servidor devolvió un error HTTP" to
                    "Error al actualizar: error desconocido"
                ),
            "ar" to (
                "خطأ في التحديث: أعاد الخادم خطأ HTTP" to
                    "خطأ في التحديث: خطأ غير معروف"
                ),
            "fr" to (
                "Erreur d’actualisation : Le serveur a renvoyé une erreur HTTP" to
                    "Erreur d’actualisation : Erreur inconnue"
                ),
            "hi" to ("अपडेट में त्रुटि: सर्वर ने HTTP त्रुटि लौटाई" to "अपडेट में त्रुटि: अज्ञात त्रुटि"),
            "pt" to ("Erro ao atualizar: o servidor retornou um erro HTTP" to "Erro ao atualizar: erro desconhecido"),
            "de" to (
                "Aktualisierungsfehler: Server meldete einen HTTP-Fehler" to
                    "Aktualisierungsfehler: Unbekannter Fehler"
                ),
            "ja" to ("更新エラー: サーバーがHTTPエラーを返しました" to "更新エラー: 不明なエラー"),
        )
        message.setSubscriptionError("http")
        expected.forEach { (tag, texts) ->
            language = tag
            assertEquals(texts.first, message.value, tag)
        }
        listOf("unknown", "untrusted details").forEach { code ->
            message.setSubscriptionError(code)
            expected.forEach { (tag, texts) ->
                language = tag
                assertEquals(texts.second, message.value, tag)
            }
        }
    }
}
