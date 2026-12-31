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
        val sections = File(
            root,
            "shared-ui/src/main/kotlin/ru/ozero/app/ui/settings/engines/SingboxMainSections.kt",
        ).readText(Charsets.UTF_8)

        val screen = source.substringAfter("internal fun SingboxMainScreen(")
            .substringBefore("private class SingboxMainDialogActions(")
        val dialogs = source.substringAfter("private fun SingboxMainDialogs(")
            .substringBefore("private fun SingboxMainTopBar(")
        val chain = sections.substringAfter("internal fun SingboxMainChain(")
            .substringBefore("private fun SingboxChainAddDialog(")
        val chainDialog = sections.substringAfter("private fun SingboxChainAddDialog(")
            .substringBefore("confirmButton =")
        assertTrue(
            source.contains("internal fun SingboxMainScreen(") &&
                screen.contains("SingboxMainDialogs(state, labels, actions, extraDialogs) { dialogs ->") &&
                screen.contains("SingboxMainChain(state, labels, actions, dialogs.addChain, dialogs.setAddChain)") &&
                dialogs.contains("var addChain by remember { mutableStateOf(false) }") &&
                dialogs.contains("addChain = addChain,") &&
                dialogs.contains("setAddChain = { addChain = it },") &&
                sections.contains("internal fun SingboxMainChain(") &&
                chain.contains("if (state.showChain) {") &&
                chain.contains("if (addChain) SingboxChainAddDialog(state, labels, actions, onAddChainChange)") &&
                sections.contains("private fun SingboxChainAddDialog(") &&
                chainDialog.contains("LazyColumn(modifier = Modifier.heightIn(max = 360.dp))") &&
                chainDialog.contains("items(state.chainAddable, key = { it.id })") &&
                chainDialog.contains("actions.chainAdd"),
            "Chain add must not compose every subscription profile in a popup on tap; large lists caused UI ANR",
        )
    }
}
