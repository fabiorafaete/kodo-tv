package com.m3u.smartphone.ui.business.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.m3u.data.repository.parental.PIN_LENGTH
import com.m3u.data.repository.parental.PinAnswer
import com.m3u.data.repository.parental.isEasyPin
import com.m3u.i18n.R.plurals
import com.m3u.i18n.R.string
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

internal enum class PinTask(val asksCurrent: Boolean, val asksNew: Boolean) {
    CREATE(asksCurrent = false, asksNew = true),
    UNLOCK(asksCurrent = true, asksNew = false),
    CHANGE(asksCurrent = true, asksNew = true),
    REMOVE(asksCurrent = true, asksNew = false),
}

private enum class PinField { CURRENT, NEW, REPEATED }

@Composable
internal fun PinDialog(
    task: PinTask,
    /** Closes the dialog by itself when the answer is [PinAnswer.Right]. */
    onSubmit: suspend (current: String, new: String) -> PinAnswer,
    onDismiss: () -> Unit,
) {
    val fields = PinField.entries.filter { field ->
        if (field == PinField.CURRENT) task.asksCurrent else task.asksNew
    }
    // Not saved anywhere: turning the phone asks for it again.
    val typed = remember { mutableStateMapOf<PinField, String>() }
    var mistake by remember { mutableStateOf<Pair<PinField, String>?>(null) }
    var isVisible by remember { mutableStateOf(false) }
    var isBusy by remember { mutableStateOf(false) }
    val focus = remember { fields.associateWith { FocusRequester() } }
    val coroutineScope = rememberCoroutineScope()
    val resources = LocalResources.current

    fun valueOf(field: PinField) = typed[field].orEmpty()

    fun mistakeOf(field: PinField): String? = when {
        valueOf(field).length < PIN_LENGTH ->
            resources.getString(string.feat_parental_error_short, PIN_LENGTH)

        field == PinField.NEW && isEasyPin(valueOf(field)) ->
            resources.getString(string.feat_parental_error_easy)

        field == PinField.REPEATED && valueOf(field) != valueOf(PinField.NEW) ->
            resources.getString(string.feat_parental_error_different)

        else -> null
    }

    fun complain(field: PinField, message: String) {
        mistake = field to message
        focus.getValue(field).requestFocus()
    }

    fun submit() {
        if (isBusy) return
        fields.forEach { field ->
            mistakeOf(field)?.let { return complain(field, it) }
        }
        mistake = null
        isBusy = true
        coroutineScope.launch {
            val answer = onSubmit(valueOf(PinField.CURRENT), valueOf(PinField.NEW))
            isBusy = false
            when (answer) {
                PinAnswer.Right -> onDismiss()
                is PinAnswer.Wrong -> {
                    typed.remove(PinField.CURRENT)
                    complain(
                        PinField.CURRENT,
                        resources.getQuantityString(
                            plurals.feat_parental_error_wrong, answer.triesLeft, answer.triesLeft
                        ),
                    )
                }

                is PinAnswer.Wait -> {
                    typed.remove(PinField.CURRENT)
                    val minutes = (answer.millis.milliseconds.inWholeSeconds + 59).toInt() / 60
                    complain(
                        PinField.CURRENT,
                        resources.getQuantityString(plurals.feat_parental_error_wait, minutes, minutes),
                    )
                }
            }
        }
    }

    LaunchedEffect(Unit) { focus.getValue(fields.first()).requestFocus() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    when (task) {
                        PinTask.CREATE -> string.feat_parental_create
                        PinTask.UNLOCK -> string.feat_parental_unlock_title
                        PinTask.CHANGE -> string.feat_parental_change
                        PinTask.REMOVE -> string.feat_parental_remove
                    }
                )
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                when (task) {
                    PinTask.CREATE -> Text(stringResource(string.feat_parental_create_notice, PIN_LENGTH))
                    PinTask.REMOVE -> Text(stringResource(string.feat_parental_remove_notice))
                    else -> {}
                }
                fields.forEach { field ->
                    val error = mistake?.takeIf { (wrong, _) -> wrong == field }?.second
                    OutlinedTextField(
                        value = valueOf(field),
                        onValueChange = { value ->
                            typed[field] = value.filter { it in '0'..'9' }.take(PIN_LENGTH)
                            if (error != null) mistake = null
                        },
                        label = {
                            Text(
                                stringResource(
                                    when (field) {
                                        PinField.CURRENT ->
                                            if (task.asksNew) string.feat_parental_field_current
                                            else string.feat_parental_field

                                        PinField.NEW -> string.feat_parental_field_new
                                        PinField.REPEATED -> string.feat_parental_field_repeat
                                    }
                                )
                            )
                        },
                        supportingText = error?.let {
                            { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                        },
                        isError = error != null,
                        singleLine = true,
                        visualTransformation = if (isVisible) VisualTransformation.None
                        else PasswordVisualTransformation(),
                        trailingIcon = if (field != fields.first()) null else {
                            {
                                IconButton(onClick = { isVisible = !isVisible }) {
                                    Icon(
                                        imageVector = if (isVisible) Icons.Rounded.VisibilityOff
                                        else Icons.Rounded.Visibility,
                                        contentDescription = stringResource(
                                            if (isVisible) string.feat_parental_conceal
                                            else string.feat_parental_reveal
                                        ),
                                    )
                                }
                            }
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.NumberPassword,
                            imeAction = if (field == fields.last()) ImeAction.Done else ImeAction.Next,
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus.getValue(field)),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::submit) {
                Text(
                    stringResource(
                        when (task) {
                            PinTask.CREATE -> string.feat_parental_create_confirm
                            PinTask.UNLOCK -> string.feat_parental_unlock_confirm
                            PinTask.CHANGE -> string.feat_parental_change_confirm
                            PinTask.REMOVE -> string.feat_parental_remove_confirm
                        }
                    )
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
