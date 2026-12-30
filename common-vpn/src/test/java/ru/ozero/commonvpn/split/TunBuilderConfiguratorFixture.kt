package ru.ozero.commonvpn.split

import android.content.pm.PackageManager

abstract class TunBuilderConfiguratorFixture {
    protected val configurator = TunBuilderConfigurator(packageName = "ru.ozero.app")

    internal fun recordingBuilder(
        failedAllowed: Set<String> = emptySet(),
        failedDisallowed: Set<String> = emptySet(),
    ) = RecordingBuilder(failedAllowed, failedDisallowed)

    internal class RecordingBuilder(
        private val failedAllowed: Set<String>,
        private val failedDisallowed: Set<String>,
    ) : TunBuilder {
        val routeCalls = mutableListOf<Pair<String, Int>>()
        val allowedCalls = mutableListOf<String>()
        val disallowedCalls = mutableListOf<String>()

        override fun addRoute(address: String, prefixLength: Int): TunBuilder {
            routeCalls += address to prefixLength
            return this
        }

        override fun addAllowedApplication(packageName: String): TunBuilder {
            allowedCalls += packageName
            if (packageName in failedAllowed) throw PackageManager.NameNotFoundException()
            return this
        }

        override fun addDisallowedApplication(packageName: String): TunBuilder {
            disallowedCalls += packageName
            if (packageName in failedDisallowed) throw PackageManager.NameNotFoundException()
            return this
        }
    }
}
