package ru.ozero.enginescore.settings

fun isCyberportalCatalogImport(url: String): Boolean = url == CyberportalCatalog.CATALOG_URL

fun planCyberportalImport(
    packs: List<CyberportalPack>,
    existingUrls: Collection<String>,
    existingAtStart: Collection<String> = emptyList(),
): List<CyberportalPack> {
    val known = existingUrls.toMutableSet()
    known.addAll(existingAtStart)
    return packs.filter { known.add(it.url) }
}
