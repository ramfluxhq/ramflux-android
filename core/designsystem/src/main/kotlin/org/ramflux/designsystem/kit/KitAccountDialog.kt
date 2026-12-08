// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import org.ramflux.designsystem.CoverAwareDialog
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.initialFocus
import org.ramflux.designsystem.requestInitialFocus

/**
 * The account a lock page, a recovery page or a confirmation acts on, in one fixed order: the avatar, the display name
 * ([name], already resolved to the neutral fallback by the caller), the short id line ([shortId], monospaced, never the full
 * id) and [status] ("Locked") last. The avatar draws [avatarName]'s initial, or the person glyph when it is null, and keeps its
 * size at every font scale.
 */
@Composable
fun KitAccountIdentity(
    name: String,
    avatarName: String?,
    accountId: String?,
    shortId: String?,
    modifier: Modifier = Modifier,
    status: String? = null,
    nameTag: String = "account-identity-name",
    statusTag: String? = null,
    /** The page's own title size for the name; false inside a confirmation, under the dialog's title. */
    large: Boolean = true
) {
    val theme = LocalRFTheme.current
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(theme.gap.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        KitAccountAvatar(avatarName, accountId, IDENTITY_AVATAR)
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = if (large) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                modifier = Modifier.kitTag(nameTag)
            )
            shortId?.takeIf { it.isNotBlank() }?.let {
                // The list row's secondary line size, never smaller: for an unnamed account it is the only identifier.
                Text(
                    it,
                    style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary, RfFonts.mono),
                    modifier = Modifier.kitTag(nameTag + "-short-id")
                )
            }
            status?.let {
                Text(
                    it,
                    style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary),
                    modifier = Modifier.kitTag(statusTag)
                )
            }
        }
    }
}

/**
 * Whether the account-exit dialogs refuse capture (`FLAG_SECURE`). The app provides `false` only in the realrun build
 * (test-only, never shipped) because UI automation cannot read a secure window; every other build keeps them secure.
 */
val LocalAccountDialogSecure = staticCompositionLocalOf { true }

/**
 * The confirmation in front of an account exit (remove from this device, sign out), one composable for every entry. It is a
 * Material 3 dialog: inset, 28 dp corners, at most 560 dp wide; the [title] is pinned at the top, the [body] (the account,
 * the consequence, an acknowledgement) scrolls, and the actions are pinned at the bottom, end-aligned in one row (Cancel as a
 * text button, then the confirm action), stacked at the full width only when they do not fit side by side. Focus starts on
 * Cancel, which sits outside the scrolling body, so taking it never scrolls the title away. The confirm action is
 * [destructive] when the action erases data on this device, primary otherwise; it uses the platform disabled look until
 * [confirmEnabled]. While [busy] nothing can be dismissed. The window follows the app-lock window rule
 * ([CoverAwareDialog]); a caller inside the cover keeps it in the cover's own window. It refuses capture as
 * [LocalAccountDialogSecure] says.
 */
@Composable
fun KitAccountDialog(
    title: String,
    confirmLabel: String,
    cancelLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    confirmEnabled: Boolean = true,
    destructive: Boolean = true,
    busy: Boolean = false,
    tag: String = "account-dialog",
    confirmTag: String = "$tag-confirm",
    cancelTag: String = "$tag-cancel",
    body: @Composable ColumnScope.() -> Unit
) {
    val theme = LocalRFTheme.current
    val cancelFocus = remember { FocusRequester() }
    val scroll = rememberScrollState()
    CoverAwareDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            securePolicy = if (LocalAccountDialogSecure.current) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff
        )
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = DIALOG_INSET.dp, vertical = DIALOG_INSET.dp), Alignment.Center) {
            val shape = RoundedCornerShape(DIALOG_CORNER.dp)
            CompositionLocalProvider(LocalContentColor provides theme.text) {
                Column(
                    modifier
                        .widthIn(min = DIALOG_MIN_WIDTH.dp, max = DIALOG_MAX_WIDTH.dp)
                        .background(theme.overlay, shape)
                        .border(dp(RfMetrics.stroke), theme.overlay_border, shape)
                        // A dialog is its own window: test tags reach the accessibility tree as ids only when set here too.
                        .semantics { testTagsAsResourceId = true }
                        .kitTag(tag)
                        .padding(top = DIALOG_PADDING.dp, bottom = (DIALOG_PADDING - ACTION_SLACK).dp)
                ) {
                    // Decision 19: focus starts on Cancel, in touch mode too. The request runs inside the dialog's own
                    // composition, where the requester is attached.
                    LaunchedEffect(Unit) { cancelFocus.requestInitialFocus() }
                    Text(
                        title,
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.padding(horizontal = DIALOG_PADDING.dp).semantics { heading() }.kitTag("$tag-title")
                    )
                    // While the body scrolls, a hairline marks the edge it scrolls under (the title above, the actions below).
                    ScrollEdge(scroll.canScrollBackward)
                    Column(
                        Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(scroll)
                            .padding(horizontal = DIALOG_PADDING.dp, vertical = theme.gap.dp)
                            .kitTag("$tag-body"),
                        verticalArrangement = Arrangement.spacedBy(theme.gap.dp),
                        content = body
                    )
                    ScrollEdge(scroll.canScrollForward)
                    DialogActions(Modifier.padding(horizontal = (DIALOG_PADDING - ACTION_SLACK).dp)) {
                        KitButton(
                            cancelLabel,
                            onDismiss,
                            Modifier.initialFocus(cancelFocus),
                            kind = KitButtonKind.Text,
                            enabled = !busy,
                            tag = cancelTag,
                            tagTarget = true
                        )
                        KitButton(
                            confirmLabel,
                            onConfirm,
                            kind = if (destructive) KitButtonKind.Destructive else KitButtonKind.Primary,
                            size = KitButtonSize.Compact,
                            enabled = confirmEnabled && !busy,
                            loading = busy,
                            tag = confirmTag,
                            tagTarget = true
                        )
                    }
                }
            }
        }
    }
}

/** A hairline across the dialog where the scrolling body has more content beyond its edge; nothing otherwise. */
@Composable
private fun ScrollEdge(shown: Boolean) {
    Box(Modifier.fillMaxWidth().height(dp(RfMetrics.stroke)).background(if (shown) LocalRFTheme.current.line else Color.Transparent))
}

/**
 * The dialog's actions: side by side at their own width and end-aligned when they fit, otherwise stacked at the full width
 * in the same order. Each action keeps at least a 48 dp touch target.
 */
@Composable
private fun DialogActions(modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = ACTION_GAP.dp.roundToPx()
        val width = constraints.maxWidth
        val natural = measurables.map { it.maxIntrinsicWidth(Constraints.Infinity) }
        val side = natural.sum() + gap * (measurables.size - 1).coerceAtLeast(0) <= width
        val placeables = measurables.mapIndexed { index, item ->
            item.measure(Constraints.fixedWidth(if (side) natural[index] else width).copy(maxHeight = constraints.maxHeight))
        }
        val height = if (side) placeables.maxOf { it.height } else placeables.sumOf { it.height } + gap * (placeables.size - 1)
        layout(width, height) {
            if (side) {
                var x = width - placeables.sumOf { it.width } - gap * (placeables.size - 1)
                placeables.forEach {
                    it.placeRelative(x, (height - it.height) / 2)
                    x += it.width + gap
                }
            } else {
                var y = 0
                placeables.forEach {
                    it.placeRelative(0, y)
                    y += it.height + gap
                }
            }
        }
    }
}

/** The identity block's avatar disc, fixed at every font scale. */
private const val IDENTITY_AVATAR = 48f

/** Material 3 dialog geometry. */
private const val DIALOG_CORNER = 28f
private const val DIALOG_MIN_WIDTH = 280f
private const val DIALOG_MAX_WIDTH = 560f
private const val DIALOG_PADDING = 24f
private const val DIALOG_INSET = 24f
private const val ACTION_GAP = 8f

/** The text action's own side inset: the actions row reaches that much nearer the dialog edge so its label aligns. */
private const val ACTION_SLACK = 12f
