package ru.ozero.enginescore.settings

fun isCyberportalCatalogImport(url: String): Boolean = url == CyberportalCatalog.CATALOG_URL

fun planCyberportalImport(
    packs: List<CyberportalPack>,
    existingUrls: Collection<String>,
    existingAtStart: Collection<String> = emptyList(),
): List<CyberportalPack> {
    fun key(url: String): String = CyberportalCatalog.packId(url)?.let { "${CyberportalCatalog.ORIGIN}/$it" } ?: url
    val known = (existingUrls + existingAtStart).mapTo(mutableSetOf(), ::key)
    return packs.filter { known.add(key(it.url)) }
}
