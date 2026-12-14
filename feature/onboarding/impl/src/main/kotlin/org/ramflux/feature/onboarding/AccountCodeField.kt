// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import org.ramflux.data.AccountCode
import org.ramflux.designsystem.LocalInAppLockCover
import org.ramflux.designsystem.kit.KitCodeField
import org.ramflux.designsystem.markAsAppLockCoverView

/**
 * The six-digit account code. Keystrokes go to [buffer] through [ErasableSecretView] in digit mode
 * (no platform text editor, no undo history); the Kit slots only learn how many digits there are.
 * Leaving the composition wipes the buffer.
 */
@Composable
internal fun AccountCodeField(
    buffer: ErasableBuffer,
    label: String,
    fieldTag: String,
    enabled: Boolean,
    error: String? = null,
    helper: String? = null,
    onEdited: () -> Unit = {}
) {
    val edited by rememberUpdatedState(onEdited)
    var filled by remember(buffer) { mutableIntStateOf(buffer.owned().size) }
    val viewRef = remember { arrayOfNulls<ErasableSecretView>(1) }
    val inCover = LocalInAppLockCover.current
    DisposableEffect(buffer) {
        buffer.onCleared = {
            viewRef[0]?.forgetImeState()
            filled = 0
            edited()
        }
        onDispose {
            buffer.onCleared = null
            viewRef[0]?.forgetImeState()
            buffer.clear()
        }
    }
    KitCodeField(
        label,
        filled,
        length = AccountCode.DIGITS,
        error = error,
        helper = helper,
        enabled = enabled,
        tag = fieldTag + "-slots"
    ) {
        AndroidView(
            factory = { context ->
                ErasableSecretView(context).apply {
                    tag = fieldTag
                    viewRef[0] = this
                    if (inCover) markAsAppLockCoverView()
                }
            },
            update = { view ->
                view.isEnabled = enabled
                // A disabled code field (a wait) cannot keep or take focus: the view refuses focus while disabled.
                if (!enabled && view.isFocused) view.clearFocus()
                view.bind(buffer, maskInput = true, maxChars = AccountCode.DIGITS, description = label, digitsOnly = true) {
                    filled = buffer.owned().size
                    edited()
                }
            },
            modifier = Modifier.matchParentSize().testTag(fieldTag)
        )
    }
}

/** Constant-time equality check over two erasable character buffers. */
internal fun constantTimeEquals(first: CharArray, second: CharArray): Boolean {
    if (first.size != second.size) return false
    var diff = 0
    for (index in first.indices) {
        diff = diff or (first[index].code xor second[index].code)
    }
    return diff == 0
}
