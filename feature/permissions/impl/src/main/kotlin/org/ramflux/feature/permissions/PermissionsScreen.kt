// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.permissions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.ramflux.data.OsPermission
import org.ramflux.data.OsPermissionRow
import org.ramflux.data.OsPermissionStatus
import org.ramflux.designsystem.HostConfirmationActions
import org.ramflux.designsystem.HostConfirmationDialog
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSheetBody
import org.ramflux.designsystem.kit.KitSheetTitle
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.kit.shapeOf
import org.ramflux.feature.permissions.api.PermissionEntry
import org.ramflux.feature.permissions.impl.R

@Composable
fun PermissionsScreen(state: PermissionsState, onAction: (PermissionsAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    // The explanation dialog is capped by the space the screen is given, never by the window size.
    BoxWithConstraints(modifier) {
        val dialogMaxHeight = maxHeight * DIALOG_HEIGHT_FRACTION
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = theme.bg,
            contentWindowInsets = WindowInsets(0, 0, 0, 0)
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.fillMaxSize()) {
                    KitPageHeader(
                        stringResource(R.string.permissions_title),
                        onBack = { onAction(PermissionsAction.Back) },
                        tag = "permissions-header"
                    )
                    if (state.problem == PermissionsProblem.BATTERY_SETTINGS_UNAVAILABLE) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            KitTipBar(
                                stringResource(R.string.permissions_battery_settings_unavailable),
                                "triangle-alert",
                                Modifier
                                    .widthIn(max = theme.column_max.dp)
                                    .fillMaxWidth()
                                    .padding(start = theme.gap.dp, end = theme.gap.dp, top = theme.gap.dp),
                                tag = "permissions-battery-unavailable"
                            )
                        }
                    }
                    Box(
                        Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Column(
                            Modifier
                                .widthIn(max = theme.column_max.dp)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .testTag("permissions-body")
                                .padding(horizontal = theme.gap.dp, vertical = theme.gap.dp),
                            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                        ) {
                            KitText(
                                stringResource(R.string.permissions_intro),
                                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, LINE_SECONDARY)
                            )
                            if (state.loading) {
                                KitTipBar(
                                    stringResource(R.string.permissions_loading),
                                    "loader-circle",
                                    loading = true,
                                    tag = "permissions-loading"
                                )
                            }
                            if (state.failed) {
                                KitTipBar(
                                    stringResource(R.string.permissions_failure),
                                    "circle-alert",
                                    tag = "permissions-failure"
                                )
                            }
                            if (state.waiting) {
                                KitTipBar(
                                    stringResource(R.string.permissions_waiting),
                                    "loader-circle",
                                    loading = true,
                                    tag = "permissions-waiting"
                                )
                            }
                            if (state.unavailable) {
                                KitTipBar(
                                    stringResource(R.string.permissions_media_help),
                                    "info",
                                    tag = "permissions-unavailable"
                                )
                            }
                            if (state.needed) {
                                val isMic = state.entry == PermissionEntry.MICROPHONE
                                KitEmpty(
                                    if (isMic) "mic-off" else "shield",
                                    stringResource(if (isMic) R.string.permissions_microphone_needed else R.string.permissions_needed),
                                    stringResource(
                                        if (isMic) R.string.permissions_microphone_needed_help else R.string.permissions_needed_help
                                    ),
                                    tag = "permissions-needed"
                                )
                            }
                            if (state.entry == PermissionEntry.SETTINGS && state.rows.isNotEmpty()) {
                                val rowsEnabled = !state.waiting && !state.loading
                                val communication = state.rows.filter { it.permission in COMMUNICATION_GROUP }
                                val mediaAndBackground = state.rows.filter { it.permission !in COMMUNICATION_GROUP }
                                if (communication.isNotEmpty()) {
                                    PermissionSection(
                                        title = stringResource(R.string.permissions_section_communication),
                                        rows = communication,
                                        enabled = rowsEnabled,
                                        onSelect = { onAction(PermissionsAction.Select(it)) }
                                    )
                                }
                                if (mediaAndBackground.isNotEmpty()) {
                                    PermissionSection(
                                        title = stringResource(R.string.permissions_section_media_background),
                                        rows = mediaAndBackground,
                                        enabled = rowsEnabled,
                                        onSelect = { onAction(PermissionsAction.Select(it)) }
                                    )
                                }
                            }
                            if (state.entry == PermissionEntry.ATTACHMENTS) {
                                AttachmentsSection(state, onAction)
                            }
                        }
                    }
                    HorizontalDivider(thickness = HAIRLINE.dp, color = theme.line)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(theme.bg)
                            .navigationBarsPadding(),
                        contentAlignment = Alignment.Center
                    ) {
                        KitButton(
                            stringResource(R.string.permissions_settings),
                            { onAction(PermissionsAction.Settings) },
                            Modifier
                                .widthIn(max = theme.column_max.dp)
                                .fillMaxWidth()
                                .padding(horizontal = theme.gap.dp, vertical = theme.gap.dp),
                            KitButtonKind.Secondary,
                            enabled = !state.waiting,
                            tag = "open-permission-settings"
                        )
                    }
                }
            }
        }
        state.explanation?.let { permission ->
            PermissionExplanationDialog(
                permission = permission,
                waiting = state.waiting,
                dialogMaxHeight = dialogMaxHeight,
                onAction = onAction
            )
        }
    }
}

@Composable
private fun PermissionSection(title: String, rows: List<OsPermissionRow>, enabled: Boolean, onSelect: (OsPermission) -> Unit) {
    val theme = LocalRFTheme.current
    KitSectionCard(title = title) {
        rows.forEachIndexed { index, row ->
            PermissionRow(
                row = row,
                enabled = enabled,
                onClick = { onSelect(row.permission) }
            )
            if (index < rows.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = DIVIDER_INSET.dp),
                    thickness = HAIRLINE.dp,
                    color = theme.line
                )
            }
        }
    }
}

@Composable
private fun PermissionRow(row: OsPermissionRow, enabled: Boolean, onClick: () -> Unit) {
    val theme = LocalRFTheme.current
    val interaction = remember { MutableInteractionSource() }
    val actionable = row.status != OsPermissionStatus.NOT_REQUIRED && row.status != OsPermissionStatus.UNAVAILABLE
    val iconBg = when (row.status) {
        OsPermissionStatus.ALLOWED -> theme.success_bg
        OsPermissionStatus.DENIED -> theme.warning_bg
        else -> theme.surface
    }
    val iconTint = when (row.status) {
        OsPermissionStatus.ALLOWED -> theme.success
        OsPermissionStatus.DENIED -> theme.warning
        else -> theme.text
    }
    val clickable = enabled && actionable
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = ROW_MIN_HEIGHT.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .testTag(row.permission.name)
            .then(
                if (actionable) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = ripple(bounded = true, color = theme.primary),
                        enabled = clickable,
                        role = Role.Button,
                        onClick = onClick
                    )
                } else {
                    Modifier
                }
            )
            .padding(horizontal = theme.gap.dp, vertical = ROW_PAD_V.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ROW_GAP.dp)
    ) {
        Box(
            Modifier
                .size(ICON_BADGE_SIZE.dp)
                .clip(shapeOf(theme.radius_md))
                .background(iconBg),
            contentAlignment = Alignment.Center
        ) {
            KitIcon(permissionIcon(row.permission), ICON_GLYPH_SIZE, iconTint)
        }
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(TEXT_GAP.dp)
        ) {
            KitText(
                stringResource(permissionLabel(row.permission)),
                style = kitStyle(theme.size_mobile_body, FontWeight.Medium, theme.text, LINE_TITLE)
            )
            KitText(
                stringResource(permissionSummary(row.permission)),
                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, LINE_SECONDARY)
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TRAILING_GAP.dp)
        ) {
            StatusPill(row.status)
            if (actionable) {
                KitIcon("chevron-right", CHEVRON_SIZE, theme.control)
            }
        }
    }
}

@Composable
private fun StatusPill(status: OsPermissionStatus) {
    val theme = LocalRFTheme.current
    val fill = when (status) {
        OsPermissionStatus.ALLOWED -> theme.success_bg
        OsPermissionStatus.DENIED -> theme.warning_bg
        OsPermissionStatus.NOT_ASKED -> theme.surface
        OsPermissionStatus.NOT_REQUIRED, OsPermissionStatus.UNAVAILABLE -> theme.surface
    }
    val textColor = when (status) {
        OsPermissionStatus.ALLOWED -> theme.success
        OsPermissionStatus.DENIED -> theme.warning
        OsPermissionStatus.NOT_ASKED -> theme.text
        OsPermissionStatus.NOT_REQUIRED, OsPermissionStatus.UNAVAILABLE -> theme.secondary
    }
    Box(
        Modifier
            .clip(shapeOf(theme.radius_full))
            .background(fill)
            .padding(horizontal = PILL_PAD_H.dp, vertical = PILL_PAD_V.dp),
        contentAlignment = Alignment.Center
    ) {
        KitText(
            stringResource(statusLabel(status)),
            style = kitStyle(theme.size_meta, FontWeight.SemiBold, textColor, LINE_TITLE)
        )
    }
}

@Composable
private fun AttachmentsSection(state: PermissionsState, onAction: (PermissionsAction) -> Unit) {
    val theme = LocalRFTheme.current
    KitSectionCard {
        Column(
            Modifier.fillMaxWidth().padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            KitText(
                stringResource(R.string.permissions_picker_help),
                style = kitStyle(theme.size_body, FontWeight.Normal, theme.text, LINE_BODY)
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                KitButton(
                    stringResource(R.string.permissions_photos),
                    { onAction(PermissionsAction.Pick(true)) },
                    Modifier.weight(1f),
                    kind = KitButtonKind.Secondary,
                    enabled = !state.waiting,
                    tag = "pick-photo"
                )
                KitButton(
                    stringResource(R.string.permissions_files),
                    { onAction(PermissionsAction.Pick(false)) },
                    Modifier.weight(1f),
                    kind = KitButtonKind.Secondary,
                    enabled = !state.waiting,
                    tag = "pick-file"
                )
            }
            KitText(
                stringResource(R.string.permissions_camera_in_chat),
                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, LINE_SECONDARY)
            )
        }
    }
    if (state.selected) {
        KitTipBar(
            stringResource(R.string.permissions_selection),
            "circle-check",
            tag = "permissions-selection"
        )
    }
}

@Composable
private fun PermissionExplanationDialog(
    permission: OsPermission,
    waiting: Boolean,
    dialogMaxHeight: androidx.compose.ui.unit.Dp,
    onAction: (PermissionsAction) -> Unit
) {
    val theme = LocalRFTheme.current
    val title = stringResource(
        when (permission) {
            OsPermission.NOTIFICATIONS -> R.string.permissions_notification_title
            OsPermission.BATTERY -> R.string.permissions_battery_title
            OsPermission.MICROPHONE -> R.string.permissions_microphone_title
            else -> R.string.permissions_camera_title
        }
    )
    val why = stringResource(
        when (permission) {
            OsPermission.NOTIFICATIONS -> R.string.permissions_notification_why
            OsPermission.BATTERY -> R.string.permissions_battery_why
            OsPermission.MICROPHONE -> R.string.permissions_microphone_why
            else -> R.string.permissions_camera_why
        }
    )
    val without = stringResource(
        when (permission) {
            OsPermission.NOTIFICATIONS -> R.string.permissions_notification_without
            OsPermission.BATTERY -> R.string.permissions_battery_without
            OsPermission.MICROPHONE -> R.string.permissions_microphone_without
            else -> R.string.permissions_camera_without
        }
    )
    val description = stringResource(R.string.permissions_confirm_description, title)
    val shape = shapeOf(theme.radius_dialog)
    HostConfirmationDialog(onDismissRequest = { onAction(PermissionsAction.Cancel) }) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = dialogMaxHeight)
                .clip(shape)
                .background(theme.overlay)
                .border(STROKE.dp, theme.overlay_border, shape)
                .verticalScroll(rememberScrollState())
                .padding(DIALOG_PAD.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ROW_GAP.dp)
            ) {
                Box(
                    Modifier
                        .size(DIALOG_ICON_BADGE.dp)
                        .clip(shapeOf(theme.radius_lg))
                        .background(theme.surface),
                    contentAlignment = Alignment.Center
                ) {
                    KitIcon(permissionIcon(permission), DIALOG_ICON_SIZE, theme.text)
                }
                KitSheetTitle(title, Modifier.weight(1f))
            }
            KitSheetBody(why, tone = theme.text)
            KitSheetBody(without)
            if (permission != OsPermission.BATTERY) {
                KitTipBar(stringResource(R.string.permissions_prompt_help), "info")
            }
            HostConfirmationActions(
                permission,
                stringResource(
                    if (permission == OsPermission.NOTIFICATIONS) {
                        R.string.permissions_not_now
                    } else {
                        R.string.permissions_cancel
                    }
                ),
                stringResource(R.string.permissions_continue),
                description,
                !waiting,
                onDeny = { onAction(PermissionsAction.Cancel) },
                onConfirm = { onAction(PermissionsAction.Continue) }
            )
        }
    }
}

internal fun permissionLabel(permission: OsPermission): Int = when (permission) {
    OsPermission.NOTIFICATIONS -> R.string.permissions_notifications
    OsPermission.MICROPHONE -> R.string.permissions_microphone
    OsPermission.CAMERA -> R.string.permissions_camera
    OsPermission.INCOMING_CALL -> R.string.permissions_incoming_call
    OsPermission.BATTERY -> R.string.permissions_battery
    OsPermission.SAVE_PHOTO -> R.string.permissions_save_photo
    OsPermission.PHOTOS_FILES -> R.string.permissions_photos_files
}

internal fun statusLabel(status: OsPermissionStatus): Int = when (status) {
    OsPermissionStatus.ALLOWED -> R.string.permissions_allowed
    OsPermissionStatus.DENIED -> R.string.permissions_denied
    OsPermissionStatus.NOT_ASKED -> R.string.permissions_not_asked
    OsPermissionStatus.NOT_REQUIRED -> R.string.permissions_not_required
    OsPermissionStatus.UNAVAILABLE -> R.string.permissions_unavailable
}

private fun permissionIcon(permission: OsPermission): String = when (permission) {
    OsPermission.NOTIFICATIONS -> "bell"
    OsPermission.MICROPHONE -> "mic"
    OsPermission.CAMERA -> "camera"
    OsPermission.INCOMING_CALL -> "phone-incoming"
    OsPermission.BATTERY -> "battery-charging"
    OsPermission.PHOTOS_FILES -> "images"
    OsPermission.SAVE_PHOTO -> "image-down"
}

private fun permissionSummary(permission: OsPermission): Int = when (permission) {
    OsPermission.NOTIFICATIONS -> R.string.permissions_notifications_summary
    OsPermission.MICROPHONE -> R.string.permissions_microphone_summary
    OsPermission.CAMERA -> R.string.permissions_camera_summary
    OsPermission.INCOMING_CALL -> R.string.permissions_media_help
    OsPermission.BATTERY -> R.string.permissions_battery_summary
    OsPermission.PHOTOS_FILES -> R.string.permissions_picker_help
    OsPermission.SAVE_PHOTO -> R.string.permissions_save_help
}

private val COMMUNICATION_GROUP = setOf(
    OsPermission.NOTIFICATIONS,
    OsPermission.MICROPHONE,
    OsPermission.CAMERA,
    OsPermission.INCOMING_CALL
)

private const val DIALOG_HEIGHT_FRACTION = 0.8f
private const val ROW_MIN_HEIGHT = 60f
private const val ROW_PAD_V = 12f
private const val ROW_GAP = 12f
private const val TEXT_GAP = 3f
private const val TRAILING_GAP = 6f
private const val ICON_BADGE_SIZE = 36f
private const val ICON_GLYPH_SIZE = 18f
private const val CHEVRON_SIZE = 14f
private const val PILL_PAD_H = 10f
private const val PILL_PAD_V = 4f
private const val DIVIDER_INSET = 64f
private const val HAIRLINE = 0.5f
private const val STROKE = 1f
private const val DIALOG_PAD = 20f
private const val DIALOG_ICON_BADGE = 40f
private const val DIALOG_ICON_SIZE = 20f
private const val DISABLED_ALPHA = 0.45f
private const val LINE_TITLE = 1.3f
private const val LINE_BODY = 1.45f
private const val LINE_SECONDARY = 1.4f
