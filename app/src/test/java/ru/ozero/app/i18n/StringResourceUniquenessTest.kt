package ru.ozero.app.i18n

import org.junit.jupiter.api.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertTrue

class StringResourceUniquenessTest {
    @Test
    fun `string names are unique within each resource configuration`() {
        val root =
            generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
                .first { File(it, "settings.gradle.kts").isFile }
        val res = File(root, "app/src/main/res")
        val duplicates = mutableListOf<String>()
        res.listFiles { file -> file.isDirectory && (file.name == "values" || file.name.startsWith("values-")) }!!
            .forEach { directory ->
                val names = mutableMapOf<String, String>()
                directory.listFiles { file -> file.extension == "xml" }!!.forEach { file ->
                    val nodes =
                        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
                            .documentElement.childNodes
                    for (index in 0 until nodes.length) {
                        val node = nodes.item(index)
                        if (node.nodeName != "string") {
                            continue
                        }
                        val name = node.attributes.getNamedItem("name").nodeValue
                        val previous = names.putIfAbsent(name, file.name)
                        if (previous != null) {
                            duplicates.add("${directory.name}/$name: $previous, ${file.name}")
                        }
                    }
                }
            }
        assertTrue(duplicates.isEmpty(), "Duplicate string resources: ${duplicates.sorted()}")
    }
}
