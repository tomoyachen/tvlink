package dev.tvlink.ui

import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.tvlink.RemoteInput
import dev.tvlink.TvTextField

/**
 * Pops up by itself when a text field gets focus on the TV. Typing is mirrored into that field
 * live (Chinese included); pinyin is only sent once a character is chosen, so the TV never shows
 * half-typed letters.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InputSheet(field: TvTextField, input: RemoteInput, onDismiss: () -> Unit) {
    var value by remember(field.id) { mutableStateOf(TextFieldValue(field.text, TextRange(field.text.length))) }
    var sent by remember(field.id) { mutableStateOf(field.text) }
    val focus = remember { FocusRequester() }
    val action = imeAction(field.imeOptions)

    fun update(new: TextFieldValue) {
        value = new
        if (new.composition == null && new.text != sent) {
            sent = new.text
            input.setText(new.text)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("电视输入", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = value,
                onValueChange = ::update,
                singleLine = !isMultiLine(field.inputType),
                visualTransformation = if (isPassword(field.inputType)) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType(field.inputType), imeAction = action.ime),
                keyboardActions = KeyboardActions(onAny = { input.enter() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { update(TextFieldValue("")) }) { Text("清空") }
                TextButton(onClick = onDismiss) { Text("收起") }
                Button(onClick = { input.enter() }, modifier = Modifier.weight(1f)) { Text(action.label) }
            }
        }
    }
    LaunchedEffect(field.id) { focus.requestFocus() }
}

private data class FieldAction(val ime: ImeAction, val label: String)

private fun imeAction(imeOptions: Int): FieldAction = when (imeOptions and EditorInfo.IME_MASK_ACTION) {
    EditorInfo.IME_ACTION_SEARCH -> FieldAction(ImeAction.Search, "搜索")
    EditorInfo.IME_ACTION_GO -> FieldAction(ImeAction.Go, "前往")
    EditorInfo.IME_ACTION_SEND -> FieldAction(ImeAction.Send, "发送")
    EditorInfo.IME_ACTION_NEXT -> FieldAction(ImeAction.Next, "下一项")
    else -> FieldAction(ImeAction.Done, "完成")
}

private fun isPassword(inputType: Int): Boolean {
    // Variations only mean something within their class: TYPE_NUMBER_VARIATION_PASSWORD has the same
    // value as TYPE_TEXT_VARIATION_URI, so a URL box must not be taken for a PIN field.
    val variation = inputType and EditorInfo.TYPE_MASK_VARIATION
    return when (inputType and EditorInfo.TYPE_MASK_CLASS) {
        EditorInfo.TYPE_CLASS_TEXT -> variation == EditorInfo.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == EditorInfo.TYPE_TEXT_VARIATION_WEB_PASSWORD
        EditorInfo.TYPE_CLASS_NUMBER -> variation == EditorInfo.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

private fun isMultiLine(inputType: Int) = inputType and EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE != 0

private fun keyboardType(inputType: Int): KeyboardType = when (inputType and EditorInfo.TYPE_MASK_CLASS) {
    EditorInfo.TYPE_CLASS_NUMBER -> KeyboardType.Number
    EditorInfo.TYPE_CLASS_PHONE -> KeyboardType.Phone
    else -> when (inputType and EditorInfo.TYPE_MASK_VARIATION) {
        EditorInfo.TYPE_TEXT_VARIATION_URI -> KeyboardType.Uri
        EditorInfo.TYPE_TEXT_VARIATION_EMAIL_ADDRESS -> KeyboardType.Email
        else -> KeyboardType.Text
    }
}
