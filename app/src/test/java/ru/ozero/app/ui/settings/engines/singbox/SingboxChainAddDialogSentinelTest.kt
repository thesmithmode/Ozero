package ru.ozero.app.ui.settings.engines.singbox

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class SingboxChainAddDialogSentinelTest {

    @Test
    fun `chain add picker uses lazy bounded list`() {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
            .first { File(it, "settings.gradle.kts").exists() }
        val source = File(
            root,
            "shared-ui/src/main/kotlin/ru/ozero/app/ui/settings/engines/SingboxMainScreen.kt",
        ).readText(Charsets.UTF_8)

        val chainDialog = source.substringAfter("if (addChain) {")
            .substringBefore("confirmButton =")
        assertTrue(
            source.contains("if (addChain) {") &&
                chainDialog.contains("LazyColumn(modifier = Modifier.heightIn(max = 360.dp))") &&
                chainDialog.contains("items(state.chainAddable, key = { it.id })") &&
                chainDialog.contains("actions.chainAdd"),
            "Chain add must not compose every subscription profile in a popup on tap; large lists caused UI ANR",
        )
    }
}
