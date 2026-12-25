package ru.ozero.app.di

import android.content.SharedPreferences
import java.io.IOException
import java.lang.reflect.Proxy

/** Android SharedPreferences interface seam; commit(false) deliberately changes memory. */
internal class StrategyBackupPreferencesDouble(initial: Map<String, Any>) {
    private val values = initial.toMutableMap()
    val commitResults = ArrayDeque<Boolean>()
    var commitCalls = 0
        private set
    var afterCommit: (Int) -> Unit = {}
    var failSnapshot = false
    var beforeRead: () -> Unit = {}

    val proxy = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getAll" -> {
                beforeRead()
                if (failSnapshot) throw IOException("synthetic unreadable snapshot")
                copyValues()
            }
            "getInt", "getLong", "getFloat", "getBoolean", "getString" -> {
                beforeRead()
                values[args[0]] ?: args[1]
            }
            "edit" -> editor()
            else -> error("Unexpected SharedPreferences method: ${method.name}")
        }
    } as SharedPreferences

    fun copyValues(): Map<String, Any> = values.toMap()

    private fun editor(): SharedPreferences.Editor {
        val changes = linkedMapOf<String, Any?>()
        return Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { editor, method, args ->
            when (method.name) {
                "putInt", "putLong", "putFloat", "putBoolean", "putString", "putStringSet" -> {
                    changes[args[0] as String] = args[1]
                    editor
                }
                "remove" -> {
                    changes[args[0] as String] = null
                    editor
                }
                "commit", "apply" -> {
                    for ((key, value) in changes) {
                        if (value == null) values.remove(key) else values[key] = value
                    }
                    if (method.name == "commit") {
                        commitCalls++
                        afterCommit(commitCalls)
                        commitResults.removeFirstOrNull() ?: true
                    } else {
                        null
                    }
                }
                else -> error("Unexpected SharedPreferences.Editor method: ${method.name}")
            }
        } as SharedPreferences.Editor
    }
}
