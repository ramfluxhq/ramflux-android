// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import kotlin.math.max
import org.ramflux.core.designsystem.R
import org.ramflux.designsystem.CoverAwareDropdownMenu
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind

data class KitHeaderAction(val icon: String, val label: String = icon, val tag: String? = null, val onClick: () -> Unit)

/** One action inside an anchored [KitHeaderMenu] dropdown. */
data class KitHeaderMenuItem(val icon: String, val label: String, val tag: String? = null, val onClick: () -> Unit)

/** Anchored top-right overflow menu inside [KitPageHeader], gated by the app-lock cover. */
@Composable
fun KitHeaderMenu(
    items: List<KitHeaderMenuItem>,
    label: String,
    modifier: Modifier = Modifier,
    icon: String = "ellipsis",
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        IconHit(icon, RfMetrics.iconAction, theme.text, { expanded = true }, label = label, tag = tag)
        CoverAwareDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(theme.overlay)
        ) {
            items.forEach { item ->
                DropdownMenuItem(
                    text = {
                        KitText(
                            item.label,
                            style = kitStyle(theme.size_body, FontWeight.Normal, theme.text, RfMetrics.lineBody)
                        )
                    },
                    leadingIcon = { KitIcon(item.icon, RfMetrics.menuIcon, theme.text) },
                    onClick = {
                        expanded = false
                        item.onClick()
                    },
                    modifier = Modifier.kitTag(item.tag)
                )
            }
        }
    }
}

data class KitTab(val icon: String, val label: String, val latin: Boolean = false, val badge: String? = null)

@Composable
fun KitStatusBar(time: String, modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    Row(
        modifier.fillMaxWidth().heightIn(
            min =
            dp(RfMetrics.statusBar)
        ).background(theme.bg).kitTag(tag).padding(horizontal = dp(RfMetrics.statusPad)),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        KitText(time, style = kitStyle(theme.size_body, FontWeight.SemiBold, theme.text, RfMetrics.lineBody, RfFonts.latin))
        Row(horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.statusGap)), verticalAlignment = Alignment.CenterVertically) {
            KitIcon("signal", RfMetrics.statusIcon, theme.text)
            KitIcon("wifi", RfMetrics.statusIcon, theme.text)
            KitIcon("battery-full", RfMetrics.statusBattery, theme.text)
        }
    }
}

@Composable
fun KitHomeIndicator(modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    Box(modifier.kitTag(tag), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(dp(RfMetrics.homeWidth), dp(RfMetrics.homeHeight))
                .clip(shapeOf(RfMetrics.homeRadius))
                .background(theme.text)
        )
    }
}

/** A page header. Titles and subtitles wrap instead of clipping; the header grows from its 60 dp frame. */
@Composable
fun KitPageHeader(
    title: String,
    modifier: Modifier = Modifier,
    large: Boolean = false,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    /** What the back arrow announces; "Navigate up" by default, or where it leads (for example "Back to accounts"). */
    backLabel: String? = null,
    /** False while the page must not be left (for example an unlock in flight): the arrow is drawn dimmed and ignores taps. */
    backEnabled: Boolean = true,
    onInfo: (() -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    actions: List<KitHeaderAction> = emptyList(),
    menuItems: List<KitHeaderMenuItem> = emptyList(),
    menuLabel: String? = null,
    menuTag: String? = null,
    divider: Boolean = true,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = dp(RfMetrics.header))
            .background(theme.bg)
            .then(if (divider) Modifier.kitHairline(theme.line) else Modifier)
            .kitTag(tag)
            .padding(
                start = dp(if (large) RfMetrics.gutter else RfMetrics.gutter),
                end = dp(if (large) RfMetrics.headerGap else RfMetrics.gutter)
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
    ) {
        if (!large && onBack != null) {
            // Material back: the arrow mirrors in right-to-left layouts and announces "Navigate up".
            IconHit(
                "arrow-back",
                RfMetrics.iconBack,
                if (backEnabled) theme.text else theme.control,
                onBack,
                label = backLabel ?: stringResource(R.string.kit_navigate_up),
                tag = tag?.let { "$it-back" },
                vector = Icons.AutoMirrored.Filled.ArrowBack,
                enabled = backEnabled
            )
        }
        // The title takes the free width; a text action is capped and wraps, so a long or enlarged label
        // cannot squeeze the title to a few letters.
        Column(Modifier.weight(1f)) {
            if (title.isNotEmpty()) {
                KitText(
                    title,
                    designLine = true,
                    style = if (large) {
                        kitStyle(theme.size_mobile_large_title, FontWeight.Bold, theme.text, RfMetrics.lineTight)
                    } else {
                        kitStyle(theme.size_title, FontWeight.SemiBold, theme.text, RfMetrics.lineTitle)
                    }
                )
            }
            if (!subtitle.isNullOrEmpty()) {
                KitText(
                    subtitle,
                    designLine = true,
                    style = kitStyle(theme.size_meta, FontWeight.Normal, theme.secondary, RfMetrics.lineMeta())
                )
            }
        }
        if (!large && onInfo != null) IconHit("info", RfMetrics.iconInfo, theme.secondary, onInfo, tag = tag?.let { "$it-info" })
        if (!large && actionLabel != null && onAction != null) {
            Box(
                Modifier
                    .widthIn(max = dp(RfMetrics.headerActionMax))
                    .heightIn(min = dp(RfMetrics.hit))
                    .semantics { contentDescription = actionLabel }
                    .clickableNoRipple(true, onAction)
                    .padding(horizontal = dp(RfMetrics.headerGap)),
                Alignment.Center
            ) {
                KitText(actionLabel, style = kitStyle(theme.size_body, FontWeight.SemiBold, theme.text, RfMetrics.lineBody))
            }
        }
        actions.forEach { action ->
            IconHit(
                action.icon,
                RfMetrics.iconAction,
                theme.text,
                action.onClick,
                label = action.label,
                tag = action.tag
            )
        }
        if (menuItems.isNotEmpty()) {
            KitHeaderMenu(
                items = menuItems,
                label = menuLabel ?: stringResource(R.string.kit_more_options),
                tag = menuTag
            )
        }
    }
}

@Composable
fun KitChatHeader(
    title: String,
    subtitle: String?,
    avatar: @Composable () -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onCall: (() -> Unit)? = null,
    onVideoCall: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    onTitleClick: (() -> Unit)? = null,
    backLabel: String = stringResource(R.string.kit_navigate_up),
    callLabel: String = "phone",
    videoCallLabel: String = "video",
    moreLabel: String = "ellipsis",
    tag: String? = null,
    ai: Boolean = false
) {
    val theme = LocalRFTheme.current
    val dark = theme.bg.luminance() < DARK_LUMINANCE_THRESHOLD
    val headerSurface = if (dark) {
        theme.surface.copy(alpha = RfMetrics.chromeGlassDarkAlpha)
    } else {
        theme.surface_white.copy(alpha = RfMetrics.chromeGlassLightAlpha)
    }
    val trailingCount = (if (onCall != null) 1 else 0) + (if (onVideoCall != null) 1 else 0) + (if (onMore != null) 1 else 0)
    val denseActions = trailingCount >= DENSE_TRAILING_ACTION_COUNT
    val headerPadH = if (denseActions) RfMetrics.chatHeaderDensePadH else RfMetrics.gutter
    val outerGap = if (denseActions) RfMetrics.chatHeaderDenseGap else RfMetrics.headerGap
    val avatarGap = if (denseActions) RfMetrics.chatHeaderDenseAvatarGap else RfMetrics.headerGap
    val iconSlot = if (denseActions) RfMetrics.chatHeaderDenseIconSlot else RfMetrics.iconButton
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = dp(RfMetrics.header))
            .background(headerSurface)
            .kitHairline(theme.line)
            .kitTag(tag)
            .padding(horizontal = dp(headerPadH), vertical = dp(RfMetrics.headerPadV)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dp(outerGap))
    ) {
        if (onBack != null) {
            IconHit(
                "arrow-back",
                RfMetrics.iconBack,
                theme.text,
                onBack,
                label = backLabel,
                tag = tag?.let { "$it-back" },
                vector = Icons.AutoMirrored.Filled.ArrowBack,
                slotSize = iconSlot
            )
        }
        Row(
            Modifier
                .weight(1f)
                .then(
                    if (onTitleClick != null) {
                        val titleInteraction = remember { MutableInteractionSource() }
                        Modifier
                            .clip(shapeOf(theme.radius_md))
                            .clickable(
                                interactionSource = titleInteraction,
                                indication = ripple(bounded = true, color = theme.primary),
                                role = Role.Button,
                                onClick = onTitleClick
                            )
                    } else {
                        Modifier
                    }
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(dp(avatarGap))
        ) {
            avatar()
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))) {
                    KitText(
                        untrustedDisplay(title, UntrustedKind.Excerpt),
                        modifier = Modifier.weight(1f, fill = false).kitTag(tag?.let { "$it-title" }),
                        designLine = true,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = kitStyle(
                            theme.size_mobile_body,
                            FontWeight.SemiBold,
                            theme.text,
                            RfMetrics.lineTitle
                        ).copy(textDirection = TextDirection.Content)
                    )
                    if (ai) KitAiMarker()
                }
                if (!subtitle.isNullOrEmpty()) {
                    KitText(
                        untrustedDisplay(subtitle, UntrustedKind.Excerpt),
                        designLine = true,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = kitStyle(
                            theme.size_meta,
                            FontWeight.Normal,
                            theme.secondary,
                            RfMetrics.lineMeta()
                        ).copy(textDirection = TextDirection.Content)
                    )
                }
            }
        }
        if (denseActions) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.chatHeaderDenseActionGap))
            ) {
                if (onCall != null) IconHit("phone", RfMetrics.iconBack, theme.text, onCall, label = callLabel, slotSize = iconSlot)
                if (onVideoCall != null) {
                    IconHit(
                        "video",
                        RfMetrics.iconBack,
                        theme.text,
                        onVideoCall,
                        label = videoCallLabel,
                        tag = "chat-video-call",
                        slotSize = iconSlot
                    )
                }
                if (onMore != null) IconHit("ellipsis", RfMetrics.iconBack, theme.text, onMore, label = moreLabel, slotSize = iconSlot)
            }
        } else {
            if (onCall != null) IconHit("phone", RfMetrics.iconBack, theme.text, onCall, label = callLabel)
            if (onVideoCall != null) {
                IconHit(
                    "video",
                    RfMetrics.iconBack,
                    theme.text,
                    onVideoCall,
                    label = videoCallLabel,
                    tag = "chat-video-call"
                )
            }
            if (onMore != null) IconHit("ellipsis", RfMetrics.iconBack, theme.text, onMore, label = moreLabel)
        }
    }
}

/**
 * Bottom scroll clearance needed by tab-root lists so the final item scrolls cleanly above the
 * floating glass [KitTabBar] capsule while still letting rows glide behind it.
 */
val LocalKitFloatingBarClearance = compositionLocalOf { Dp(0f) }

/** Computes bottom list clearance for a visible floating [KitTabBar] over [bottomInset]. */
@Composable
fun kitFloatingBarClearance(bottomInset: WindowInsets): Dp {
    val inset = with(LocalDensity.current) { bottomInset.getBottom(this).toDp() }
    return inset + dp(
        RfMetrics.tabCapsuleHeight +
            RfMetrics.tabCapsuleMarginTop +
            RfMetrics.tabCapsuleMarginBottom +
            RfMetrics.tabClearanceExtra
    )
}

/**
 * Compact floating translucent glass capsule bottom tab bar. Floats above [bottomInset] with
 * horizontal inset, subtle specular border, soft shadow, smooth animated brand-accent active pill,
 * and native Material ripple feedback.
 */
@Composable
fun KitTabBar(
    tabs: List<KitTab>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    bottomInset: WindowInsets = WindowInsets.navigationBars,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val dark = theme.bg.luminance() < DARK_LUMINANCE_THRESHOLD
    val glassSurface = if (dark) {
        theme.surface.copy(alpha = RfMetrics.tabGlassDarkAlpha)
    } else {
        theme.surface_white.copy(alpha = RfMetrics.tabGlassLightAlpha)
    }
    val glassBorder = if (dark) {
        theme.line_strong.copy(alpha = RfMetrics.tabGlassBorderDarkAlpha)
    } else {
        theme.line.copy(alpha = RfMetrics.tabGlassBorderLightAlpha)
    }
    val specularBorder = Brush.verticalGradient(
        colors = listOf(
            Color.White.copy(alpha = if (dark) RfMetrics.tabSpecularTopDarkAlpha else RfMetrics.tabSpecularTopLightAlpha),
            glassBorder
        )
    )
    val shadowColor = theme.text.copy(alpha = if (dark) RfMetrics.tabShadowDarkAlpha else RfMetrics.tabShadowLightAlpha)
    val capsuleShape = RoundedCornerShape(dp(RfMetrics.tabCapsuleRadius))
    val pillShape = RoundedCornerShape(dp(RfMetrics.tabPillRadius))
    Box(
        modifier
            .fillMaxWidth()
            .kitTag(tag)
            .windowInsetsPadding(bottomInset)
            .padding(
                start = dp(RfMetrics.tabCapsuleMarginH),
                end = dp(RfMetrics.tabCapsuleMarginH),
                top = dp(RfMetrics.tabCapsuleMarginTop),
                bottom = dp(RfMetrics.tabCapsuleMarginBottom)
            )
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = dp(RfMetrics.tabCapsuleHeight))
                .shadow(
                    elevation = dp(RfMetrics.tabCapsuleShadow),
                    shape = capsuleShape,
                    ambientColor = shadowColor,
                    spotColor = shadowColor
                )
                .clip(capsuleShape)
                .background(glassSurface)
                .border(dp(RfMetrics.tabCapsuleBorder), specularBorder, capsuleShape)
                .padding(dp(RfMetrics.tabCapsuleInnerPad)),
            horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.tabPillGap)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            tabs.forEachIndexed { index, tab ->
                val on = index == selected
                val interaction = remember { MutableInteractionSource() }
                val pillFill by animateColorAsState(
                    targetValue = if (on) {
                        theme.primary.copy(
                            alpha = if (dark) RfMetrics.tabActivePillDarkAlpha else RfMetrics.tabActivePillLightAlpha
                        )
                    } else {
                        Color.Transparent
                    },
                    animationSpec = tween(TAB_TRANSITION_MS),
                    label = "tab-pill"
                )
                val pillBorder by animateColorAsState(
                    targetValue = if (on) {
                        theme.primary.copy(
                            alpha = if (dark) RfMetrics.tabActivePillBorderDarkAlpha else RfMetrics.tabActivePillBorderLightAlpha
                        )
                    } else {
                        Color.Transparent
                    },
                    animationSpec = tween(TAB_TRANSITION_MS),
                    label = "tab-pill-border"
                )
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = dp(RfMetrics.tabCapsuleHeight - RfMetrics.tabCapsuleInnerPad * 2))
                        .clip(pillShape)
                        .background(pillFill, pillShape)
                        .border(dp(RfMetrics.tabCapsuleBorder), pillBorder, pillShape)
                        .semantics {
                            contentDescription = tab.label
                            this.selected = on
                        }
                        .clickable(
                            interactionSource = interaction,
                            indication = ripple(bounded = true, color = theme.primary),
                            role = Role.Tab,
                            onClick = { onSelect(index) }
                        )
                        .kitTag(tag?.let { "$it-$index" }),
                    contentAlignment = Alignment.Center
                ) {
                    KitTabCell(tab, on)
                }
            }
        }
    }
}

/**
 * The navigation rail used instead of [KitTabBar] at medium and expanded window widths. It offers the
 * same destinations with the same active brand-accent pill and ripple feedback, stacked from the top,
 * and pads itself by [bottomInset]. Labels wrap instead of clipping.
 */
@Composable
fun KitNavigationRail(
    tabs: List<KitTab>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    bottomInset: WindowInsets = WindowInsets.navigationBars,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val dark = theme.bg.luminance() < DARK_LUMINANCE_THRESHOLD
    val pillShape = RoundedCornerShape(dp(RfMetrics.tabPillRadius))
    Column(
        modifier
            .fillMaxHeight()
            .width(dp(RfMetrics.rail))
            .background(theme.bg)
            .kitHairlineEnd(theme.line)
            .kitTag(tag)
            .windowInsetsPadding(bottomInset)
            .padding(top = dp(RfMetrics.tabPadTop)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.railGap))
    ) {
        tabs.forEachIndexed { index, tab ->
            val on = index == selected
            val interaction = remember { MutableInteractionSource() }
            val pillFill by animateColorAsState(
                targetValue = if (on) {
                    theme.primary.copy(
                        alpha = if (dark) RfMetrics.tabActivePillDarkAlpha else RfMetrics.tabActivePillLightAlpha
                    )
                } else {
                    Color.Transparent
                },
                animationSpec = tween(TAB_TRANSITION_MS),
                label = "rail-pill"
            )
            val pillBorder by animateColorAsState(
                targetValue = if (on) {
                    theme.primary.copy(
                        alpha = if (dark) RfMetrics.tabActivePillBorderDarkAlpha else RfMetrics.tabActivePillBorderLightAlpha
                    )
                } else {
                    Color.Transparent
                },
                animationSpec = tween(TAB_TRANSITION_MS),
                label = "rail-pill-border"
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = dp(RfMetrics.railPadH))
                    .heightIn(min = dp(RfMetrics.hit))
                    .clip(pillShape)
                    .background(pillFill, pillShape)
                    .border(dp(RfMetrics.tabCapsuleBorder), pillBorder, pillShape)
                    .semantics {
                        contentDescription = tab.label
                        this.selected = on
                    }
                    .clickable(
                        interactionSource = interaction,
                        indication = ripple(bounded = true, color = theme.primary),
                        role = Role.Tab,
                        onClick = { onSelect(index) }
                    )
                    .kitTag(tag?.let { "$it-$index" })
                    .padding(horizontal = dp(RfMetrics.railPadH)),
                contentAlignment = Alignment.Center
            ) {
                KitTabCell(tab, on)
            }
        }
    }
}

/** Icon, optional badge and label of one destination, shared by the tab bar and the rail. */
@Composable
private fun KitTabCell(tab: KitTab, on: Boolean, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val tint by animateColorAsState(
        targetValue = if (on) theme.primary else theme.secondary.copy(alpha = RfMetrics.tabInactiveAlpha),
        animationSpec = tween(TAB_TRANSITION_MS),
        label = "tab-tint"
    )
    Column(
        modifier
            .heightIn(min = dp(RfMetrics.tab))
            .padding(vertical = dp(RfMetrics.tabCapsuleInnerPad)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.tabGap), Alignment.CenterVertically)
    ) {
        Box(Modifier.size(dp(RfMetrics.tabIcon)), contentAlignment = Alignment.Center) {
            KitIcon(tab.icon, RfMetrics.tabIcon, tint)
            if (tab.badge != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = dp(RfMetrics.badgeX), y = dp(RfMetrics.badgeY))
                        .heightIn(min = dp(RfMetrics.tabBadge))
                        .widthIn(min = dp(RfMetrics.tabBadgeMin))
                        .clip(shapeOf(theme.radius_md))
                        .background(theme.badge)
                        .padding(horizontal = dp(RfMetrics.tabBadgePad)),
                    contentAlignment = Alignment.Center
                ) {
                    KitText(
                        tab.badge,
                        style = kitStyle(theme.size_mobile_caption, FontWeight.SemiBold, theme.on_badge, RfMetrics.lineTitle)
                    )
                }
            }
        }
        KitText(
            tab.label,
            textAlign = TextAlign.Center,
            style = kitStyle(
                theme.size_mobile_caption,
                if (on) FontWeight.SemiBold else FontWeight.Medium,
                tint,
                RfMetrics.lineTitle,
                if (tab.latin) RfFonts.latin else RfFonts.ui
            )
        )
    }
}

private const val DARK_LUMINANCE_THRESHOLD = 0.5f
private const val TAB_TRANSITION_MS = 180
private const val DENSE_TRAILING_ACTION_COUNT = 3

@Composable
fun KitIconButton(
    icon: String,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tag: String? = null,
    tint: androidx.compose.ui.graphics.Color? = null
) {
    val theme = LocalRFTheme.current
    val iconTint = when {
        tint != null && enabled -> tint
        tint != null -> tint.copy(alpha = RfMetrics.disabledAlpha)
        enabled -> theme.text
        else -> theme.control
    }
    if (enabled) {
        IconHit(icon, RfMetrics.iconAction, iconTint, onClick, modifier, label, tag)
    } else {
        Box(
            modifier.size(dp(RfMetrics.iconButton)).semantics { contentDescription = label }.kitTag(tag),
            contentAlignment = Alignment.Center
        ) {
            KitIcon(icon, RfMetrics.iconAction, iconTint)
        }
    }
}

@Composable
internal fun IconHit(
    icon: String,
    size: Float,
    tint: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = icon,
    tag: String? = null,
    vector: ImageVector? = null,
    enabled: Boolean = true,
    slotSize: Float = RfMetrics.iconButton
) {
    val theme = LocalRFTheme.current
    val hit = dp(RfMetrics.hit)
    val slot = dp(slotSize)
    val interaction = remember { MutableInteractionSource() }
    Layout(modifier = modifier, content = {
        Box(
            Modifier
                .size(hit)
                .semantics { contentDescription = label }
                .clickable(
                    interactionSource = interaction,
                    indication = ripple(bounded = false, radius = dp(RfMetrics.hit / 2f), color = theme.primary),
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick
                )
                .kitTag(tag),
            contentAlignment = Alignment.Center
        ) {
            if (vector != null) Icon(vector, null, Modifier.size(dp(size)), tint) else KitIcon(icon, size, tint)
        }
    }) { measurables, constraints ->
        val hitPx = hit.roundToPx()
        val slotPx = slot.roundToPx()
        val placeable = measurables[0].measure(
            constraints.copy(minWidth = hitPx, maxWidth = hitPx, minHeight = hitPx, maxHeight = hitPx)
        )
        layout(slotPx, slotPx) { placeable.placeRelative((slotPx - hitPx) / 2, (slotPx - hitPx) / 2) }
    }
}

/**
 * Reports the drawn slot and places a hit target at least 48 dp on each side over it. [slotWidth] and
 * [slotHeight] are the drawn minimum; content that needs more room, such as text at a large font scale,
 * grows the slot and the hit target with it.
 */
@Composable
internal fun HitOverlap(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    slotWidth: Float? = null,
    slotHeight: Float? = null,
    enabled: Boolean = true,
    label: String? = null,
    tag: String? = null,
    content: @Composable () -> Unit
) {
    val theme = LocalRFTheme.current
    val hit = dp(RfMetrics.hit)
    val width = slotWidth?.let { dp(it) }
    val height = slotHeight?.let { dp(it) }
    val interaction = remember { MutableInteractionSource() }
    Layout(modifier = modifier, content = {
        Box(contentAlignment = Alignment.Center) { content() }
        Box(
            Modifier
                .semantics {
                    if (label != null) contentDescription = label
                }
                .clickable(
                    interactionSource = interaction,
                    indication = ripple(bounded = false, radius = dp(RfMetrics.hit / 2f), color = theme.primary),
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick
                )
                .kitTag(tag)
        )
    }) { measurables, constraints ->
        val hitPx = hit.roundToPx()
        val minW = (width?.roundToPx() ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
        val minH = (height?.roundToPx() ?: 0).coerceIn(constraints.minHeight, constraints.maxHeight)
        val drawn = measurables[0].measure(constraints.copy(minWidth = minW, minHeight = minH))
        val hitW = max(drawn.width, hitPx)
        val hitH = max(drawn.height, hitPx)
        val target = measurables[1].measure(Constraints.fixed(hitW, hitH))
        layout(drawn.width, drawn.height) {
            drawn.placeRelative(0, 0)
            target.placeRelative((drawn.width - hitW) / 2, (drawn.height - hitH) / 2)
        }
    }
}

private fun RfMetrics.lineMeta(): Float = lineTitle
