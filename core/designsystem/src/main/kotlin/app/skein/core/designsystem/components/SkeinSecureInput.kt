package app.skein.core.designsystem.components

import android.os.Build
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue

/**
 * Design-system IME interceptor applying Threat Model §9 hardening
 * (`autoCorrectEnabled = false`, `TYPE_TEXT_FLAG_NO_SUGGESTIONS`, and API 26+
 * `IME_FLAG_NO_PERSONALIZED_LEARNING`) to design-system inputs such as
 * [SkeinRenameDialog] that hold vault titles.
 */
internal object SkeinSecureImeInterceptor : PlatformTextInputInterceptor {
    override suspend fun interceptStartInputMethod(
        request: PlatformTextInputMethodRequest,
        nextHandler: PlatformTextInputSession,
    ): Nothing {
        val secureRequest =
            PlatformTextInputMethodRequest { outAttrs ->
                val connection = request.createInputConnection(outAttrs)
                applySkeinNoLearningFlags(outAttrs)
                connection
            }
        return nextHandler.startInputMethod(secureRequest)
    }
}

internal fun applySkeinNoLearningFlags(outAttrs: EditorInfo) {
    outAttrs.inputType = outAttrs.inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }
}

/**
 * Hardened [OutlinedTextField] wrapper used inside `:core:designsystem`
 * components (allowlisted in `RawTextFieldTest`).
 */
@Composable
internal fun SkeinSecureOutlinedTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    label: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    singleLine: Boolean = false,
    shape: Shape,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    InterceptPlatformTextInput(interceptor = SkeinSecureImeInterceptor) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier,
            label = label,
            supportingText = supportingText,
            isError = isError,
            singleLine = singleLine,
            shape = shape,
            keyboardOptions =
                KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = keyboardType,
                    imeAction = imeAction,
                ),
            keyboardActions = keyboardActions,
        )
    }
}

/**
 * Hardened [BasicTextField] wrapper used inside `:core:designsystem`
 * components (such as [SkeinSearchField], allowlisted in `RawTextFieldTest`).
 */
@Composable
internal fun SkeinSecureBasicTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    singleLine: Boolean = false,
    textStyle: TextStyle = TextStyle.Default,
    cursorBrush: Brush,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    interactionSource: MutableInteractionSource? = null,
    decorationBox: @Composable (innerTextField: @Composable () -> Unit) -> Unit = { it() },
) {
    InterceptPlatformTextInput(interceptor = SkeinSecureImeInterceptor) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier,
            singleLine = singleLine,
            textStyle = textStyle,
            cursorBrush = cursorBrush,
            keyboardOptions =
                KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = keyboardType,
                    imeAction = imeAction,
                ),
            keyboardActions = keyboardActions,
            interactionSource = interactionSource,
            decorationBox = decorationBox,
        )
    }
}
