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
        val directories = res.listFiles { it.isDirectory && (it.name == "values" || it.name.startsWith("values-")) }!!
        val duplicates = directories.flatMap(::duplicatesIn)
        assertTrue(duplicates.isEmpty(), "Duplicate string resources: ${duplicates.sorted()}")
    }

    private fun duplicatesIn(directory: File): List<String> {
        val names = mutableMapOf<String, String>()
        return directory.listFiles { it.extension == "xml" }!!.flatMap { file ->
            stringNames(file).mapNotNull { name ->
                names.putIfAbsent(name, file.name)?.let { "${directory.name}/$name: $it, ${file.name}" }
            }
        }
    }

    private fun stringNames(file: File): List<String> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement.childNodes
        return (0 until nodes.length).mapNotNull { index ->
            val node = nodes.item(index)
            if (node.nodeName == "string") node.attributes.getNamedItem("name").nodeValue else null
        }
    }
}
