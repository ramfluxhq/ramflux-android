// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitSheetBody
import org.ramflux.designsystem.kit.KitSheetHandle
import org.ramflux.designsystem.kit.KitSheetTitle
import org.ramflux.designsystem.kit.shapeOf

/**
 * A confirmation over the screen: nothing happens until [onConfirm] is tapped; the scrim, the back key and [cancel] dismiss it.
 * Every confirmation of the group screens uses it, so none can happen by a stray tap, and all share one title style.
 */
@Composable
internal fun BoxScope.ConfirmPanel(
    title: String,
    body: String,
    confirm: String,
    cancel: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    tag: String,
    /** False for a confirmation of something that is not a loss (Approve, Make admin): the button is the primary one. */
    destructive: Boolean = true,
    /** The person named in the title is an agent: the AI marker and [note] show under the body. */
    ai: Boolean = false,
    note: String? = null,
    confirmTag: String = "$tag-confirm",
    cancelTag: String = "$tag-cancel"
) {
    if (LocalAppLockCovered.current) return
    val theme = LocalRFTheme.current
    // Initial focus and the first TalkBack stop are on Cancel: a confirmation that grants authority or destroys something is never
    // one key press or one swipe-and-tap away from its confirm button.
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
    BackHandler(onBack = onCancel)
    Box(
        Modifier.fillMaxSize().background(theme.scrim)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onCancel)
            .testTag("$tag-scrim")
    )
    Column(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(theme.overlay, shapeOf(theme.radius_sheet)).padding(theme.gap.dp)
            .semantics {
                isTraversalGroup = true
                paneTitle = title
            }
            .testTag(tag),
        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
    ) {
        KitSheetHandle()
        // The question is the most prominent text, the body supports it, and the buttons follow.
        KitSheetTitle(title, tag = "$tag-title")
        KitSheetBody(body, tag = "$tag-body")
        if (ai) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)) {
                KitAiMarker()
                if (note != null) KitMeta(note, tag = "$tag-agent-note")
            }
        }
        KitButton(
            confirm,
            onConfirm,
            Modifier.fillMaxWidth(),
            kind = if (destructive) KitButtonKind.Destructive else KitButtonKind.Primary,
            tag = confirmTag
        )
        KitButton(
            cancel,
            onCancel,
            Modifier.fillMaxWidth().focusRequester(cancelFocus).semantics { traversalIndex = CANCEL_FIRST },
            kind = KitButtonKind.Secondary,
            tag = cancelTag
        )
    }
}

private const val HALF = .5f
private const val CANCEL_FIRST = -1f
