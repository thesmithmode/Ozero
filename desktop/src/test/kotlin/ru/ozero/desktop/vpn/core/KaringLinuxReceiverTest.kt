package ru.ozero.desktop.vpn.core

import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringLinuxReceiverTest {
    @Test
    fun `receiver requires the same live UI and binary at reconnect`() {
        val token = KaringLinuxReceiver.Token(
            Path.of("/opt/karing/karing"), 2, 3, "digest", 1000, 20, "400", "karing", "fp",
        )
        assertTrue(KaringLinuxReceiver.sameIdentity(token, token))
        val changes = listOf(
            token.copy(executable = Path.of("/other/karing")), token.copy(device = 4), token.copy(inode = 4),
            token.copy(digest = "changed"), token.copy(uid = 1001), token.copy(pid = 21), token.copy(start = "401"),
            token.copy(desktopToken = "/other/karing"), token.copy(fingerprint = "changed"),
            token.copy(unassociated = true),
        )
        changes.forEach { assertFalse(KaringLinuxReceiver.sameIdentity(token, it)) }
    }

    @Test
    fun `receipt requires exact route and a canonical installation fingerprint`() {
        val route = DesktopVpnRouteOwner("tun0", "karing", 7)
        val fingerprint = "a".repeat(64)
        fun receipt() = JSONObject().put("interface", "tun0").put("interfaceIndex", 7)
            .put("owner", "karing").put("installationFingerprint", fingerprint)
        assertEquals(fingerprint, KaringLinuxReceiver.receiptFingerprint(receipt(), route))
        assertNull(KaringLinuxReceiver.receiptFingerprint(JSONObject(), route))
        assertNull(KaringLinuxReceiver.receiptFingerprint(receipt().put("interfaceIndex", 8), route))
        assertNull(KaringLinuxReceiver.receiptFingerprint(receipt().put("interfaceIndex", "7"), route))
        assertNull(KaringLinuxReceiver.receiptFingerprint(receipt().put("interface", "TUN0"), route))
        assertNull(KaringLinuxReceiver.receiptFingerprint(receipt().put("interface", JSONObject.NULL), route))
        assertNull(KaringLinuxReceiver.receiptFingerprint(receipt().put("owner", "other"), route))
        assertNull(KaringLinuxReceiver.receiptFingerprint(receipt().put("extra", true), route))
        assertNull(KaringLinuxReceiver.receiptFingerprint(receipt().put("installationFingerprint", "/private"), route))
        assertNull(
            KaringLinuxReceiver.receiptFingerprint(receipt().put("installationFingerprint", "A".repeat(64)), route),
        )
        assertNull(
            KaringLinuxReceiver.receiptFingerprint(receipt().put("installationFingerprint", "a".repeat(63)), route),
        )
    }
}
