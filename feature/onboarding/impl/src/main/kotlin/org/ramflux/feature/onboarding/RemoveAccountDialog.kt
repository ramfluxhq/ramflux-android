// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitAccountDialog
import org.ramflux.feature.onboarding.impl.R

/**
 * The confirmation in front of "remove from this device", the shared account-exit dialog ([KitAccountDialog]) with the
 * acknowledgement. One tap never removes: the destructive button enables only after the person ticks "I understand". The
 * account is named by its avatar, [accountName] and the short id line of [accountId] (D-2). The dialog closes when the app
 * stops; [failed] shows the generic failure line and keeps everything as it was.
 */
@Composable
internal fun RemoveAccountDialog(
    accountName: String?,
    accountId: String?,
    busy: Boolean,
    failed: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val theme = LocalRFTheme.current
    var understood by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { onDismiss() }
    // Shown above the app-lock cover only when the cover itself opens it (under LocalInAppLockCover).
    KitAccountDialog(
        title = stringResource(R.string.ui_remove_dialog_title),
        confirmLabel = stringResource(R.string.ui_remove_dialog_confirm),
        cancelLabel = stringResource(R.string.ui_remove_dialog_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmEnabled = understood,
        busy = busy,
        tag = "remove-dialog",
        confirmTag = "remove-confirm",
        cancelTag = "remove-cancel"
    ) {
        AccountIdentity(accountName, accountId = accountId, nameTag = "remove-dialog-name", large = false)
        Text(stringResource(R.string.ui_remove_dialog_body), style = MaterialTheme.typography.bodyMedium)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = MIN_TOUCH.dp)
                .toggleable(value = understood, enabled = !busy, role = Role.Checkbox, onValueChange = { understood = it })
                .testTag("remove-understand"),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(checked = understood, onCheckedChange = null, enabled = !busy)
            Text(
                stringResource(R.string.ui_remove_dialog_understand),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(start = theme.gap.dp)
            )
        }
        if (failed) StatusLine(stringResource(R.string.app_lock_remove_failed), tag = "remove-failed")
    }
}

/** The acknowledgement row's least height: a 48 dp touch target. */
private const val MIN_TOUCH = 48
