package ru.ozero.desktop

import java.util.prefs.AbstractPreferences
import java.util.prefs.PreferencesFactory

// A worker outlives each temporary user.home. The Windows provider also ignores java.util.prefs.userRoot.
internal class DesktopTestPreferencesFactory : PreferencesFactory {
    private val user = Node(null, "")
    private val system = Node(null, "")

    override fun userRoot(): AbstractPreferences = user

    override fun systemRoot(): AbstractPreferences = system

    private class Node(parent: Node?, name: String) : AbstractPreferences(parent, name) {
        private val values = mutableMapOf<String, String>()
        private val children = mutableMapOf<String, Node>()

        override fun putSpi(key: String, value: String) {
            values[key] = value
        }

        override fun getSpi(key: String): String? = values[key]

        override fun removeSpi(key: String) {
            values.remove(key)
        }

        override fun keysSpi() = values.keys.toTypedArray()

        override fun childrenNamesSpi() = children.keys.toTypedArray()

        override fun childSpi(name: String): AbstractPreferences = children.getOrPut(name) { Node(this, name) }

        override fun removeNodeSpi() {
            (parent() as Node).children.remove(name())
        }

        override fun syncSpi() = Unit

        override fun flushSpi() = Unit
    }
}
