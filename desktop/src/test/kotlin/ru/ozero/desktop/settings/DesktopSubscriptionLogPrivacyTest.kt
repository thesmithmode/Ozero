package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSubscriptionLogPrivacyTest {
    @TempDir
    lateinit var directory: Path

    private val details = listOf(
        "https://feed.invalid/list;slotA,slotB'partC?invite=shortCode#labelA",
        """{"tag":"node\"aliasA","server":"node.invalid","short_id":"idA","host":"front\"tailA","public_key":"keyA"}""",
        """{"serverAddress":"camelA","server_address":"snakeB","server-address":"dashC"}""",
        """{"private_key":"privA","endpoint_pub_key":"pubB","endpoint_v4":"edgeC","endpoint_v6":"edgeD",""" +
            """"endpoint_h2_v4":"edgeE","endpoint_h2_v6":"edgeF","ipv4":"ipG","ipv6":"ipH","id":"deviceI",""" +
            """"access_token":"accessJ","license":"licenseK"}""",
        """{"transport":{"host":["first.invalid","second.invalid"],"path":"/demoPath","service_name":"serviceL"}} HTTP 502""",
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
    fun exportedRefreshFailureRetainsTheStatusAfterEveryMaskedField() {
        val store = DesktopLogStore(directory.resolve("desktop.log"))
        val message = (details + "HTTP 408").joinToString("\n")
        store.appendFailure("Subscription", "refresh failed", IOException(message))
        val destination = directory.resolve("export.log")
        DesktopLogExport.write(destination, store.readRecent().joinToString("\n"))
        val exported = Files.readString(destination)
        assertPrivate(exported)
        assertTrue("HTTP 408" in exported)
    }

    @Test
    fun refreshCauseAndOrdinaryDiagnosticsKeepOnlySafeDetails() {
        val path = directory.resolve("desktop.log")
        val store = DesktopLogStore(path)
        val cause = IOException(details.joinToString("\n"))
        val failure = DesktopSubscriptionRefreshException("http", "refresh failed", cause)
        store.appendFailure("Subscription", "refresh failed", failure)
        val journal = Files.readString(path)
        assertTrue("IOException" in journal)
        assertPrivate(journal)

        details.forEach { store.append(DesktopLogStore.Level.WARN, "Subscription", it) }
        assertPrivate(Files.readString(path))
    }

    @Test
    fun displayAndFileExportIndependentlyScrubOldSubscriptionDiagnostics() {
        val path = directory.resolve("desktop.log")
        val legacy = details.joinToString("\n")
        Files.writeString(path, legacy)
        assertPrivate(DesktopLogStore(path).readRecent().joinToString("\n"))

        val destination = directory.resolve("export.log")
        DesktopLogExport.write(destination, legacy)
        assertPrivate(Files.readString(destination))
    }

    @Test
    fun credentialedAndMalformedLinksNeverExposeTheirPathOrQueryOnRepeatedExport() {
        val source = "HTTP 503 https://user:pw@feed.invalid/privateRoute?invite=abc " +
            "https://[bad/brokenRoute https://user@bad_host/otherRoute"
        val safe = DesktopLogExport.sanitize(source)
        assertTrue("HTTP 503 https://<redacted>@feed.invalid" in safe)
        assertTrue(safe == DesktopLogExport.sanitize(safe))
        listOf("user", "pw", "privateRoute", "invite", "abc", "brokenRoute", "otherRoute").forEach {
            assertFalse(it in safe, it)
        }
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
            "shortA", "secondB", "thirdC", "fourthD", "fifthE", "sixthF", "seventhG", "eighthH", "ninthI",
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
    fun legacyContinuationContextSurvivesTailSelectionAndFileExport() {
        val path = directory.resolve("desktop.log")
        val raw = folded.joinToString("\r\n")
        Files.writeString(path, raw)
        val store = DesktopLogStore(path)
        val tail = store.readRecent(folded.size - 1)
        assertTrue(tail.size == folded.size - 1)
        assertFolded(tail.joinToString("\n"))

        val destination = directory.resolve("export.log")
        DesktopLogExport.write(destination, raw)
        val exported = Files.readString(destination)
        assertFolded(exported)
        assertTrue(exported.lines().size == folded.size)
        assertTrue(exported.endsWith("complete"))
    }

    @Test
    fun privateHeaderInMessageDoesNotConsumeNextStackFrame() {
        val path = directory.resolve("desktop.log")
        val store = DesktopLogStore(path)
        val message = folded.joinToString("\n") + "\nAuthorization: Basic value\n\tat demo.Frame.run(Frame.kt:4)"
        store.append(DesktopLogStore.Level.ERROR, "Subscription", message)
        val recorded = Files.readString(path)
        assertFolded(recorded)
        assertTrue("at demo.Frame.run(Frame.kt:4)" in recorded)
    }

    @Test
    fun rotatedHeaderProtectsContinuationEvenWhenOnlyCurrentLinesAreDisplayed() {
        val path = directory.resolve("desktop.log")
        Files.writeString(directory.resolve("desktop.log.1"), "Authorization: Bearer")
        Files.writeString(path, "rotatedMarker\nHTTP 204 recovered")
        val store = DesktopLogStore(path)
        for (limit in listOf(2, 3)) {
            val lines = store.readRecent(limit)
            assertTrue(lines.size == limit)
            assertFalse("rotatedMarker" in lines.joinToString())
            assertTrue(lines.last() == "HTTP 204 recovered")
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
