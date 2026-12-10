// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem

import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester

/**
 * The control a confirmation starts on (for example Cancel of a destructive confirmation): [requester] moves focus to it. A
 * button takes focus only outside touch mode by default, so the request would fail on a phone; this control is made
 * focusable in touch mode as well. Input focus is what a hardware keyboard acts on, and its focus event is what a screen
 * reader follows. Request it from the composition that holds the control (inside a dialog, from the dialog's content).
 */
fun Modifier.initialFocus(requester: FocusRequester): Modifier = focusRequester(requester).focusProperties { canFocus = true }

/**
 * Requests the initial focus set up by [initialFocus]. A requester that is not attached (the control is not in the
 * composition, for example a Cancel that a later change shows only conditionally) is a no-op: Compose logs a warning and
 * focus stays where it is.
 */
fun FocusRequester.requestInitialFocus() {
    requestFocus()
}
