// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.ramflux.core.designsystem.R
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitNotepadAvatar
import org.ramflux.designsystem.kit.untrustedDisplay

/** Conversation row geometry with a host-owned exact count and manual-unread trailing presentation.
 * The generated row accepts UInt, so it cannot represent the SDK's complete unsigned64 domain.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ExactConversationRow(
    id: String,
    title: String,
    summary: String,
    timestamp: String,
    unread: String,
    isUnread: Boolean,
    onSelect: (String) -> Unit,
    /** The accessibility text of a warning glyph beside the title (a contact whose identity changed); null shows none. */
    warning: String? = null,
    ai: Boolean = false,
    onLongSelect: ((String) -> Unit)? = null,
    longClickLabel: String? = null,
    isNotepad: Boolean = false,
    pinned: Boolean = false
) {
    val theme = LocalRFTheme.current
    val layout = LocalRFLayout.current
    val count = localizedUnsigned(unread)
    val markedUnread = stringResource(R.string.marked_unread)
    val unreadDescription = UiText.Quantity(R.plurals.unread_messages, unread.toULong()).render()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val clickModifier = if (onLongSelect != null) {
        Modifier.combinedClickable(
            interactionSource = interaction,
            indication = ripple(bounded = true, color = theme.primary),
            role = Role.Button,
            onClick = { onSelect(id) },
            onLongClick = { onLongSelect(id) },
            onLongClickLabel = longClickLabel
        )
    } else {
        Modifier.clickable(
            interactionSource = interaction,
            indication = ripple(bounded = true, color = theme.primary),
            role = Role.Button
        ) { onSelect(id) }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = layout.rowHeight.dp)
            .background(if (pressed) theme.primary.copy(alpha = ROW_PRESS_ALPHA) else androidx.compose.ui.graphics.Color.Transparent)
            .then(clickModifier)
            .semantics(mergeDescendants = true) { testTag = "conversation:$id" }.padding(start = theme.gap.dp),
        horizontalArrangement = Arrangement.spacedBy((theme.gap * .75f).dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isNotepad) {
            KitNotepadAvatar(layout.avatarSize, Modifier.clearAndSetSemantics {}, tag = "notepad-avatar")
        } else if (ai) {
            KitAvatar("", layout.avatarSize, KitAvatarKind.Agent, Modifier.clearAndSetSemantics {})
        } else {
            Box(
                Modifier.size(
                    layout.avatarSize.dp
                ).background(theme.avatar_person, RoundedCornerShape(theme.radius_full.dp)).clearAndSetSemantics {},
                contentAlignment = Alignment.Center
            ) { Text(title.take(1), fontSize = layout.avatarTextSize.sp, color = theme.text) }
        }
        Column(
            Modifier.weight(1f).heightIn(min = layout.rowHeight.dp).padding(end = theme.gap.dp)
                .drawBehind { drawLine(theme.line, Offset(0f, size.height), Offset(size.width, size.height), layout.hairline.dp.toPx()) },
            verticalArrangement = Arrangement.spacedBy((theme.gap * .125f).dp, Alignment.CenterVertically)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp)) {
                Text(
                    untrustedDisplay(title, UntrustedKind.Excerpt),
                    Modifier.weight(1f),
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                    color = theme.text,
                    fontSize = theme.size_mobile_body.sp,
                    fontWeight = if (isUnread) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (warning != null) {
                    org.ramflux.designsystem.kit.KitIcon("triangle-alert", 16f, theme.warning, description = warning)
                }
                if (ai) KitAiMarker()
                Text(
                    timestamp,
                    color = if (isUnread) theme.primary else theme.secondary,
                    fontWeight = if (isUnread) FontWeight.SemiBold else FontWeight.Normal,
                    fontSize = theme.size_mobile_caption.sp
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp)) {
                if (summary.isNotEmpty()) {
                    Text(
                        untrustedDisplay(summary, UntrustedKind.Excerpt),
                        Modifier.weight(1f),
                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                        color = theme.secondary,
                        fontSize = theme.size_body.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (isUnread) {
                    if (unread == "0") {
                        Box(
                            Modifier.size((theme.gap * .5f).dp).background(theme.badge, RoundedCornerShape(theme.radius_full.dp))
                                .semantics { contentDescription = markedUnread }
                        )
                    } else {
                        Text(
                            count,
                            Modifier.background(theme.badge, RoundedCornerShape(theme.radius_chip.dp))
                                .padding(horizontal = (theme.gap * .5f).dp).semantics { contentDescription = unreadDescription },
                            color = theme.on_badge,
                            fontSize = theme.size_meta.sp
                        )
                    }
                }
                if (pinned) {
                    org.ramflux.designsystem.kit.KitIcon("pin", PIN_ICON_SIZE, theme.secondary)
                }
            }
        }
    }
}

private const val ROW_PRESS_ALPHA = 0.08f
private const val PIN_ICON_SIZE = 14f
