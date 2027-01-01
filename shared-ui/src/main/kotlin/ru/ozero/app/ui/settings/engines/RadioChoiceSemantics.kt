package ru.ozero.app.ui.settings.engines

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString

internal fun Modifier.radioChoiceSemantics(
    label: String,
    isSelected: Boolean,
    choiceRole: Role? = Role.RadioButton,
): Modifier = clearAndSetSemantics {
    if (choiceRole != null) role = choiceRole
    selected = isSelected
    text = AnnotatedString(label)
}
