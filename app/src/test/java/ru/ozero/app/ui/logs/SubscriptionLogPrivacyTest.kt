package ru.ozero.app.ui.logs

import android.util.Log
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import java.io.File
import java.io.IOException
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.logging.UnifiedLogger

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionLogPrivacyTest : LogsViewModelFixture() {
    private val details = listOf(
        "https://feed.invalid/list;slotA,slotB'partC?invite=shortCode#labelA",
        """{"tag":"node\"aliasA","server":"node.invalid","short_id":"idA","host":"front\"tailA","public_key":"keyA"}""",
        """{"serverAddress":"camelA","server_address":"snakeB","server-address":"dashC"}""",
        """{"private_key":"privA","endpoint_pub_key":"pubB","endpoint_v4":"edgeC","endpoint_v6":"edgeD",""" +
            """"endpoint_h2_v4":"edgeE","endpoint_h2_v6":"edgeF","ipv4":"ipG","ipv6":"ipH","id":"deviceI",""" +
            """"access_token":"accessJ","license":"licenseK"}""",
        """{"transport":{"host":["first.invalid","second.invalid"],""" +
            """"path":"/demoPath","service_name":"serviceL"}} HTTP 502""",
        """{"transport":{"host":["brokenA","brokenB" HTTP 504""",
        "access_token=plainAccess endpoint_v4=plainEdge ipv6=plainIp",
        "Subscription-Userinfo: upload=12345; download=67890; expire=192837",
        "username=aliceA public_key=plainKeyB server=plain.invalid",
        """tag=aliasA username="Alice Cooper" HTTP 503""",
        """tag='hiddenTagB labelB' username="Demo\" FamilyC" HTTP 429""",
        "Cookie=a=firstA; b=secondB",
        "Set-Cookie=a=thirdC; b=fourthD",
    )

    @Test
    fun copiedRefreshFailureRetainsTheStatusAfterEveryMaskedField() = runTest(dispatcher) {
        initUnifiedLogger()
        val message = (details + "HTTP 408").joinToString("\n")
        UnifiedLogger.error("Subscription", "refresh failed", IOException(message))
        val copied = vm.copyAll()
        assertPrivate(copied)
        assertTrue("HTTP 408" in copied)
    }

    @Test
    fun refreshFailureStoresOnlySafeDiagnostics() {
        initUnifiedLogger()
        UnifiedLogger.error("Subscription", "refresh failed", IOException(details.joinToString("\n")))

        val journal = UnifiedLogger.read()
        assertTrue("IOException" in journal)
        assertPrivate(journal)
    }

    @Test
    fun copyAndFilteredFileScrubOldRefreshDetails() = runTest(dispatcher) {
        initUnifiedLogger()
        val legacy = details.joinToString("\n") { logLine("ERROR", "Subscription", it) }
        assertNotNull(UnifiedLogger.file()).writeText(legacy + "\n")
        var file: File? = null
        vm.createFilteredFile(LogLevel.ERROR) { file = it }
        runCurrent()

        assertPrivate(vm.copyAll())
        assertPrivate(assertNotNull(file).readText())
    }

    private val folded = listOf(
        "Authorization: Basic shortA",
        "\tsecondB",
        " thirdC",
        "HTTP 429 retry",
        "Authorization:",
        "Bearer fourthD",
        "password:",
        "fifthE",
        "\"public_key\":",
        "  \"sixthF\",",
        "Authorization: Bearer",
        "2026-06-07T12:00:00Z INFO [Subscription] recovered",
        "Cookie: a=seventhG; b=eighthH",
        "\tninthI",
        "\"access_token\":",
        "\"nextAccessM\",",
        "\"endpoint_h2_v6\":",
        "\"nextEdgeN\",",
        "\"host\": [",
        "\"firstHostO\",",
        "\"secondHostP\"],",
        "\"host\":",
        "[\"thirdHostQ\",",
        "\"fourthHostR\"] HTTP 405",
        "password=",
        " twelfthL",
        "password=tenthJ",
        " eleventhK",
        """    "status": "ok",""",
        "HTTP 204 complete",
    )

    private fun assertFolded(text: String) {
        listOf(
            "shortA", "ondB", "thirdC", "fourthD", "fifthE", "sixthF", "seventhG", "eighthH", "ninthI",
            "tenthJ", "eleventhK", "twelfthL", "nextAccessM", "nextEdgeN", "firstHostO", "secondHostP",
            "thirdHostQ", "fourthHostR",
        ).forEach { marker -> assertFalse(marker in text, marker) }
        assertTrue("\"status\": \"ok\"" in text)
        assertTrue("HTTP 405" in text)
        assertTrue("HTTP 429 retry" in text)
        assertTrue("INFO [Subscription] recovered" in text)
        assertTrue("HTTP 204 complete" in text)
    }

    @Test
    fun legacyContinuationContextSurvivesCopyTailAndFilteredFile() = runTest(dispatcher) {
        initUnifiedLogger()
        val raw = logLine("ERROR", "Subscription", folded.joinToString("\r\n"))
        assertNotNull(UnifiedLogger.file()).writeText(raw)
        assertFolded(UnifiedLogger.read())
        assertFolded(UnifiedLogger.readTail(raw.substringAfter("\r\n").toByteArray().size.toLong()))
        assertFolded(UnifiedLogger.readTail(raw.substringAfter("sec").toByteArray().size.toLong()))
        assertFolded(vm.copyAll())
        val clipboard = sanitizeClipboardLogText(raw)
        assertFolded(clipboard)
        assertTrue(clipboard.lines().size == folded.size)
        assertTrue(clipboard.endsWith("complete"))

        var file: File? = null
        vm.createFilteredFile(LogLevel.ERROR) { file = it }
        runCurrent()
        assertFolded(assertNotNull(file).readText())
    }

    @Test
    fun incompleteHeaderDoesNotConsumeNextAndroidEntryOrStackFrame() {
        val next = logLine("ERROR", "Subscription", "retry was scheduled")
        val raw = "Authorization: Bearer\n$next\nAuthorization: Basic value\n\tat demo.Frame.run(Frame.kt:4)"
        val safe = sanitizeClipboardLogText(raw)
        assertTrue(next in safe)
        assertTrue("at demo.Frame.run(Frame.kt:4)" in safe)
    }

    @Test
    fun foldedValuesAreRemovedBeforeTheFailureReachesDisk() {
        initUnifiedLogger()
        UnifiedLogger.error("Subscription", "refresh failed", IOException(folded.joinToString("\n")))
        assertFolded(assertNotNull(UnifiedLogger.file()).readText())
    }

    @Test
    fun unfinishedArchiveDoesNotMergeWithCurrentRecord() {
        initUnifiedLogger()
        val current = assertNotNull(UnifiedLogger.file())
        File(current.parentFile, "ozero.log.prev").writeText("Authorization: Bearer")
        val next = logLine("ERROR", "Subscription", "recovered")
        current.writeText(next)
        assertTrue(UnifiedLogger.read().lines().last() == next)
        assertTrue(UnifiedLogger.readTail().lines().last() == next)
    }

    @Test
    fun cookieParametersDoNotReachLogcatOrDiskEvenInASingleLine() {
        initUnifiedLogger()
        val message = slot<String>()
        mockkStatic(Log::class)
        try {
            every { Log.e("Subscription", capture(message)) } returns 0
            for (header in listOf("Cookie:", "Cookie=", "Set-Cookie=")) {
                UnifiedLogger.error("Subscription", "HTTP 403 $header uid=firstMarker; sid=secondMarker")
                listOf(message.captured, assertNotNull(UnifiedLogger.file()).readText()).forEach {
                    assertTrue("HTTP 403" in it)
                    assertFalse("firstMarker" in it)
                    assertFalse("secondMarker" in it)
                }
            }
        } finally {
            unmockkStatic(Log::class)
        }
    }

    @Test
    fun tailCannotRevealTheEndOfAnOversizedField() {
        initUnifiedLogger()
        val next = logLine("INFO", "Subscription", "recovered")
        val suffix = "markerOnly\n$next"
        assertNotNull(UnifiedLogger.file()).writeText("password=" + "a".repeat(8192) + suffix)
        val tail = UnifiedLogger.readTail(suffix.toByteArray().size.toLong())
        assertFalse("markerOnly" in tail)
        assertTrue(tail.lines().last() == next)
    }

    @Test
    fun rotatedHeaderProtectsContinuationEvenWhenOnlyCurrentBytesAreRead() {
        initUnifiedLogger()
        val current = assertNotNull(UnifiedLogger.file())
        File(current.parentFile, "ozero.log.prev").writeText("Authorization: Bearer")
        val next = logLine("INFO", "Subscription", "recovered")
        current.writeText("rotatedMarker\n$next")
        for (text in listOf(UnifiedLogger.read(), UnifiedLogger.readTail(current.length()))) {
            assertFalse("rotatedMarker" in text)
            assertTrue(text.lines().last() == next)
        }
    }

    private fun assertPrivate(text: String) {
        assertTrue("HTTP 502" in text)
        assertTrue("HTTP 504" in text)
        assertTrue("HTTP 503" in text)
        assertTrue("HTTP 429" in text)
        listOf(
            "feed.invalid", "slotA", "slotB", "partC", "shortCode", "labelA", "aliasA", "node.invalid",
            "camelA", "snakeB", "dashC", "aliceA", "plainKeyB", "plain.invalid",
            "privA", "pubB", "edgeC", "edgeD", "edgeE", "edgeF", "ipG", "ipH", "deviceI", "accessJ", "licenseK",
            "first.invalid", "second.invalid", "demoPath", "serviceL", "brokenA", "brokenB",
            "plainAccess", "plainEdge", "plainIp",
            "firstA", "secondB", "thirdC", "fourthD",
            "Alice", "Cooper", "hiddenTagB", "labelB", "Demo", "FamilyC",
            "idA", "tailA", "keyA", "upload=12345", "download=67890", "expire=192837",
        ).forEach { marker -> assertFalse(marker in text, marker) }
    }
}
