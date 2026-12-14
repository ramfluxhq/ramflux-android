// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.ramflux.core.designsystem.R
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.render

/**
 * UI model for the unified My Contact Card screen shared across Contacts and Settings.
 * [cardLink] is the `ramflux://contact/v3/...` link for copy/share (falling back to [cardText]);
 * [cardText] is the full `ramflux-card:v3:` text shown in the collapsible card section;
 * [qrPayload] and [qrKind] describe the compact scannable QR payload encoded into [qrModules].
 */
@Immutable
data class KitMyContactCardModel(
    val loading: Boolean = true,
    val failed: Boolean = false,
    val failureMessage: UiText? = null,
    val displayName: String? = null,
    val username: String? = null,
    val cardText: String? = null,
    val cardLink: String? = null,
    val qrPayload: String? = null,
    val qrKind: ContactCardQrKind? = null,
    val qrModules: Int = 0
)

/**
 * Unified flagship My Contact Card body shared by Contacts (`MY_CARD`) and Settings (`MyContactCard`).
 * Shows the centered identity + crisp white QR container + copy/share buttons, a direct scan row when
 * [onScan] is supplied, and a collapsible full encrypted card section that keeps `my-card-text` mounted.
 */
@Composable
fun KitMyContactCardContent(
    model: KitMyContactCardModel,
    lendQr: (((Int, Int) -> Boolean) -> Unit) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onScan: (() -> Unit)? = null
) {
    val theme = LocalRFTheme.current
    val context = LocalContext.current
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
    ) {
        when {
            model.loading -> KitSectionCard {
                Column(
                    Modifier.fillMaxWidth().padding(dp(HERO_PAD_V)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                ) {
                    KitSpinner(RfMetrics.heroGlyph, theme.primary)
                    KitMeta(stringResource(R.string.kit_my_card_loading))
                }
            }
            model.failed -> {
                KitTipBar(model.failureMessage?.render() ?: stringResource(R.string.kit_my_card_failed), "circle-alert")
                KitButton(
                    stringResource(R.string.kit_my_card_retry),
                    onRetry,
                    Modifier.fillMaxWidth(),
                    kind = KitButtonKind.Secondary,
                    tag = "my-card-retry"
                )
            }
            model.cardText != null -> {
                val cardText = model.cardText
                val sharePayload = model.cardLink?.takeIf { it.isNotBlank() } ?: cardText
                val cleanUsername = model.username?.trim()?.trimStart(USERNAME_PREFIX)?.takeIf { it.isNotEmpty() }
                var copied by remember(sharePayload) { mutableStateOf(false) }
                var textExpanded by remember(cardText) { mutableStateOf(false) }
                LaunchedEffect(copied) {
                    if (copied) {
                        delay(COPIED_RESET_MS)
                        copied = false
                    }
                }

                KitSectionCard {
                    Column(
                        Modifier.fillMaxWidth().padding(theme.gap.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                    ) {
                        if (!model.displayName.isNullOrBlank() || cleanUsername != null) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(dp(IDENTITY_GAP))
                            ) {
                                model.displayName?.takeIf { it.isNotBlank() }?.let { name ->
                                    UntrustedText(
                                        name,
                                        kind = UntrustedKind.Name,
                                        style = kitStyle(theme.size_title, FontWeight.SemiBold, theme.text, RfMetrics.lineTitle)
                                            .copy(textAlign = TextAlign.Center)
                                    )
                                }
                                if (cleanUsername != null) {
                                    val badgeShape = shapeOf(theme.radius_chip)
                                    Box(
                                        Modifier
                                            .clip(badgeShape)
                                            .background(theme.primary.copy(alpha = BADGE_BG_ALPHA))
                                            .padding(horizontal = dp(BADGE_PAD_H), vertical = dp(BADGE_PAD_V))
                                            .testTag("my-card-username")
                                    ) {
                                        KitText(
                                            stringResource(R.string.kit_my_card_username_badge, cleanUsername),
                                            style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.primary, RfMetrics.lineTitle)
                                        )
                                    }
                                }
                            }
                        }

                        if (model.qrModules > 0) {
                            val qrShape = shapeOf(theme.radius_card)
                            Box(
                                Modifier
                                    .widthIn(max = dp(QR_FRAME_MAX))
                                    .fillMaxWidth()
                                    .clip(qrShape)
                                    .background(Color.White, qrShape)
                                    .border(dp(RfMetrics.stroke), theme.line, qrShape)
                                    .padding(theme.gap.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                KitQrCode(
                                    model.qrModules,
                                    lendQr,
                                    stringResource(R.string.kit_my_card_qr),
                                    tag = "my-card-qr"
                                )
                            }
                        } else {
                            KitMeta(stringResource(R.string.kit_my_card_too_long), Modifier.fillMaxWidth())
                        }

                        val caption = when (model.qrKind) {
                            ContactCardQrKind.USERNAME -> stringResource(
                                R.string.kit_my_card_qr_caption_username,
                                cleanUsername ?: model.qrPayload.orEmpty().trimStart(USERNAME_PREFIX)
                            )
                            ContactCardQrKind.PRINCIPAL_ID -> stringResource(R.string.kit_my_card_qr_caption_principal)
                            ContactCardQrKind.FULL_LINK, null -> stringResource(R.string.kit_my_card_qr_caption_full)
                        }
                        KitText(
                            caption,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = dp(CAPTION_PAD_H)),
                            textAlign = TextAlign.Center,
                            style = kitStyle(theme.size_meta, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary)
                        )

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)
                        ) {
                            Box(Modifier.weight(1f)) {
                                KitButton(
                                    stringResource(if (copied) R.string.kit_my_card_copied else R.string.kit_my_card_copy),
                                    {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        clipboard?.setPrimaryClip(ClipData.newPlainText("", sharePayload))
                                        copied = true
                                    },
                                    Modifier.fillMaxWidth(),
                                    kind = KitButtonKind.Secondary,
                                    tag = "my-card-copy"
                                )
                            }
                            Box(Modifier.weight(1f)) {
                                KitButton(
                                    stringResource(R.string.kit_my_card_share),
                                    {
                                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                            .putExtra(Intent.EXTRA_TEXT, sharePayload)
                                        // In its own task, so the share sheet never sits above the app-lock cover in this one.
                                        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    },
                                    Modifier.fillMaxWidth(),
                                    tag = "my-card-share"
                                )
                            }
                        }
                    }
                }

                if (onScan != null) {
                    KitSectionCard {
                        KitRow(
                            label = stringResource(R.string.kit_my_card_scan),
                            onClick = onScan,
                            icon = "scan-line",
                            divider = false,
                            testTag = "my-card-scan"
                        )
                    }
                }

                KitSectionCard(
                    modifier = Modifier.testTag("my-card-text"),
                    title = stringResource(R.string.kit_my_card_full_title)
                ) {
                    KitRow(
                        label = stringResource(if (textExpanded) R.string.kit_my_card_hide_text else R.string.kit_my_card_show_text),
                        onClick = { textExpanded = !textExpanded },
                        icon = "file-text",
                        trailing = KitRowTrailing.None,
                        divider = textExpanded,
                        trailingContent = {
                            KitIcon(
                                "chevron-down",
                                RfMetrics.iconInfo,
                                theme.secondary,
                                Modifier.rotate(if (textExpanded) CHEVRON_EXPANDED_DEGREES else CHEVRON_COLLAPSED_DEGREES)
                            )
                        },
                        testTag = "my-card-text-toggle"
                    )
                    if (textExpanded) {
                        Box(Modifier.fillMaxWidth().padding(theme.gap.dp)) {
                            LtrCode(cardText, Modifier.fillMaxWidth(), groupSize = CARD_GROUP, tag = "my-card-text-full")
                        }
                    }
                }

                KitMeta(
                    stringResource(R.string.kit_my_card_explanation),
                    Modifier.fillMaxWidth().padding(horizontal = dp(CAPTION_PAD_H))
                )
            }
        }
    }
}

private const val USERNAME_PREFIX = '@'
private const val CARD_GROUP = 8
private const val QR_FRAME_MAX = 256f
private const val HERO_PAD_V = 32f
private const val IDENTITY_GAP = 6f
private const val BADGE_BG_ALPHA = 0.12f
private const val BADGE_PAD_H = 12f
private const val BADGE_PAD_V = 4f
private const val CAPTION_PAD_H = 4f
private const val CHEVRON_COLLAPSED_DEGREES = 0f
private const val CHEVRON_EXPANDED_DEGREES = 180f
private const val COPIED_RESET_MS = 2_000L
