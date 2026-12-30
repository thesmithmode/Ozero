package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.createDesktopSingboxAutomaticPlan
import ru.ozero.desktop.engines.singbox.DesktopSingboxAutomaticTarget
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.singboxfmt.V2RayFmt

internal class DesktopSingboxAutomaticXhttpTest {
    @Test
    fun `incompatible xhttp is excluded before the candidate budget`() {
        val nativeGroup = autoSubscription("native.example")
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@xhttp.example:443?type=xhttp&security=tls",
        )
        val imported = (1..51).map { DesktopSubscriptionProfile.importedXhttp(nativeGroup.id, "Node $it", bean) }
        val group = nativeGroup.copy(profiles = imported + nativeGroup.profiles)
        val plan = createDesktopSingboxAutomaticPlan(
            listOf(group), emptyList(), false, group.id,
            profileFilter = { it.importedXhttpJson == null },
        )
        assertEquals(1, plan.candidateCount)
        assertEquals(1, plan.targets.size)
        org.junit.jupiter.api.Assertions.assertTrue(plan.targets.single() is DesktopSingboxAutomaticTarget.Native)
    }

    @Test
    fun `native URLTest segments and xhttp follow candidate ranking`() {
        val group = autoSubscription("first.example", "last.example")
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@middle.example:443?type=xhttp&security=tls",
        )
        val middle = DesktopSubscriptionProfile.importedXhttp(group.id, "middle", bean)
        val mixed = group.copy(profiles = listOf(group.profiles[0], middle, group.profiles[1]))
        val plan = createDesktopSingboxAutomaticPlan(listOf(mixed), emptyList(), false, group.id)
        assertEquals(3, plan.candidateCount)
        assertEquals(3, plan.targets.size)
        assertEquals(middle, (plan.targets[1] as DesktopSingboxAutomaticTarget.Xhttp).profile)
        val first = (plan.targets[0] as DesktopSingboxAutomaticTarget.Native).profile.sourceJson
        val last = (plan.targets[2] as DesktopSingboxAutomaticTarget.Native).profile.sourceJson
        org.junit.jupiter.api.Assertions.assertTrue(first.contains("first.example"))
        org.junit.jupiter.api.Assertions.assertTrue(last.contains("last.example"))
    }

    @Test
    fun `group auto selects a validated xhttp profile and respects country filters`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val first = DesktopSubscriptionProfile.importedXhttp("group", "🇩🇪 Germany", bean)
        val second = DesktopSubscriptionProfile.importedXhttp("group", "🇫🇷 France", bean.apply { path = "/next" })
        val group = DesktopSubscriptionGroup("group", "Group", "", profiles = listOf(first, second))
        val plan = createDesktopSingboxAutomaticPlan(listOf(group), emptyList(), false, group.id, setOf("DE"))
        assertEquals(DesktopSingboxAutomaticTarget.Xhttp(second), plan.targets.single())
        assertEquals(1, plan.candidateCount)
        assertThrows(IllegalArgumentException::class.java) {
            createDesktopSingboxAutomaticPlan(listOf(group), listOf(first.id), false, group.id)
        }
    }
}
