package com.recompanion.app

import android.view.InputDevice
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp

// Controller / D-pad support. Compose already moves focus with the D-pad; this file makes the
// focused item easy to see from a distance and puts focus somewhere sensible after a screen change.

/** A clear outline around whatever the controller is pointing at. Invisible when using touch. */
internal fun Modifier.focusRing(shape: Shape = RoundedCornerShape(12.dp)): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.primary
    onFocusChanged { focused = it.hasFocus }
        .then(if (focused) Modifier.border(3.dp, color, shape) else Modifier)
}

/**
 * Moves controller focus to this item when it appears and [wanted] is true.
 * Does nothing in touch mode, so touch users never see a stray highlight.
 */
internal fun Modifier.focusWhenShown(wanted: Boolean = true): Modifier = composed {
    val requester = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(wanted) {
        if (wanted && inputMode.inputMode == InputMode.Keyboard) runCatching { requester.requestFocus() }
    }
    focusRequester(requester)
}

/** True when a game controller is connected (built-in controls on a handheld count). */
internal fun gamepadConnected(): Boolean = InputDevice.getDeviceIds().any { id ->
    val device = InputDevice.getDevice(id) ?: return@any false
    !device.isVirtual && device.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD
}

// The app's buttons: Material buttons plus the focus outline. Files in this package pick these
// up instead of the Material ones simply by not importing androidx.compose.material3.Button etc.

private val ButtonShape = RoundedCornerShape(50)

@Composable
internal fun Button(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    androidx.compose.material3.Button(onClick, modifier.focusRing(ButtonShape), enabled, content = content)

@Composable
internal fun OutlinedButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    androidx.compose.material3.OutlinedButton(onClick, modifier.focusRing(ButtonShape), enabled, content = content)

@Composable
internal fun TextButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    androidx.compose.material3.TextButton(onClick, modifier.focusRing(ButtonShape), enabled, content = content)
