package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class InstalledLinuxVpnHandoverLabGuardTest {
    private data class Files(
        override val markerOwner: String = "root",
        override val markerWritable: Boolean = false,
        override val markedNamespace: String = "net:[1]\n",
        override val currentNamespace: String = "net:[1]",
        override val resolverLines: List<String> = listOf("nameserver 127.0.0.53"),
    ) : InstalledLinuxPolicyTunSmoke.LabFiles

    private class Dependencies : InstalledLinuxVpnLifecycleSmoke.RunDependencies {
        override var osName = "Linux"
        override var helperAvailable = true
        override var labFiles: InstalledLinuxPolicyTunSmoke.LabFiles = Files()
        var links = "1: lo: <UP>\n2: lab0@if5: <UP>\n3: foreign0: <UP>"
        var code = 0
        override fun ip(vararg arguments: String): InstalledLinuxVpnLifecycleSmoke.CommandResult {
            assertEquals(listOf("-o", "link", "show"), arguments.toList())
            return InstalledLinuxVpnLifecycleSmoke.CommandResult(code, links)
        }
        override fun pkexecAuthorizationAvailable(): Boolean = error("Unexpected authorization")
        override fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean):
            InstalledLinuxVpnLifecycleSmoke.LifecycleSession = error("Unexpected session")
    }

    @Test
    fun `private lab guard rejects unsafe environments and namespaces`() {
        val dependencies = Dependencies()
        InstalledLinuxVpnHandoverSmoke.requirePrivateLab(dependencies, "1")
        fun rejected(flag: String? = "1") {
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnHandoverSmoke.requirePrivateLab(dependencies, flag)
            }
        }
        rejected(null)
        dependencies.osName = "Windows"
        rejected()
        dependencies.osName = "Linux"
        dependencies.helperAvailable = false
        rejected()
        dependencies.helperAvailable = true
        for (files in listOf(
            Files(markerOwner = "user"), Files(markerWritable = true),
            Files(currentNamespace = "net:[2]"), Files(resolverLines = emptyList()),
            Files(resolverLines = listOf("nameserver 1.1.1.1")),
        )) {
            dependencies.labFiles = files
            rejected()
        }
        dependencies.labFiles = Files()
        dependencies.code = 1
        rejected()
        dependencies.code = 0
        for (links in listOf(
            "", "invalid", "1: lo: <UP>\n2: lab0: <UP>",
            "1: lo: <UP>\n2: lab0: <UP>\n3: foreign0: <UP>\n4: eth0: <UP>",
            "1: lo: <UP>\n2: lab0: <UP>\n3: foreign0: <UP>\n4: foreign0: <UP>",
            "1: lo: <UP>\nmalformed\n3: foreign0: <UP>",
        )) {
            dependencies.links = links
            rejected()
        }
    }

    @Test
    fun `private lab guard rejects platform before reading filesystem or inspecting links`() {
        val dependencies = Dependencies()
        val inaccessible = object : InstalledLinuxVpnLifecycleSmoke.RunDependencies by dependencies {
            override val labFiles: InstalledLinuxPolicyTunSmoke.LabFiles get() = error("Unexpected file access")
            override fun ip(vararg arguments: String): InstalledLinuxVpnLifecycleSmoke.CommandResult =
                error("Unexpected network inspection")
        }
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnHandoverSmoke.requirePrivateLab(inaccessible, null)
        }
        dependencies.osName = "Windows"
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnHandoverSmoke.requirePrivateLab(inaccessible, "1")
        }
        dependencies.osName = "Linux"
        dependencies.helperAvailable = false
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnHandoverSmoke.requirePrivateLab(inaccessible, "1")
        }
    }
}
