package ru.ozero.app.di

import android.content.Context
import org.json.JSONObject
import ru.ozero.singboxsubscription.GroupSeeder

/** The installed APK, not an imported backup, defines which subscription URLs are built in. */
internal fun bundledSingboxGroups(context: Context): List<GroupSeeder.PresetGroup> {
    val data = context.assets.open("singbox/preset_groups.json").bufferedReader().use { it.readText() }
    return parseBundledSingboxGroups(data)
}

internal fun parseBundledSingboxGroups(data: String): List<GroupSeeder.PresetGroup> {
    val groups = JSONObject(data).getJSONArray("groups")
    return (0 until groups.length()).map { index ->
        val group = groups.getJSONObject(index)
        GroupSeeder.PresetGroup(
            name = group.getString("name"), url = group.getString("url"),
            provider = group.optString("provider"), id = group.optString("id"),
            previousUrls = if (group.has("previousUrls")) {
                group.getJSONArray("previousUrls").let { urls ->
                    (0 until urls.length()).map { urls.getString(it) }
                }
            } else {
                emptyList()
            },
        )
    }
}
