// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.designsystem.kit

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import org.ramflux.designsystem.LocalRFTheme

enum class KitAvatarKind { Person, Agent, Channel }

@Composable
fun KitAvatar(
    label: String,
    size: Float,
    kind: KitAvatarKind,
    modifier: Modifier = Modifier,
    icon: String = "orbit",
    ring: Boolean = false,
    tag: String? = null,
    imagePath: String? = null
) {
    val theme = LocalRFTheme.current
    val shape = if (kind == KitAvatarKind.Agent) shapeOf(agentRadius(size)) else CircleShape
    val fill = when (kind) {
        KitAvatarKind.Person -> theme.avatar_person
        KitAvatarKind.Agent -> theme.agent_av
        KitAvatarKind.Channel -> theme.surface
    }
    val bitmap = remember(imagePath) {
        if (imagePath.isNullOrBlank()) null else runCatching { BitmapFactory.decodeFile(imagePath)?.asImageBitmap() }.getOrNull()
    }
    Box(
        modifier
            .size(dp(size))
            .kitBackdrop()
            .clip(shape)
            .background(fill)
            .then(if (ring) Modifier.border(dp(RfMetrics.emphasis), theme.text, shape) else Modifier)
            .kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            when (kind) {
                // The initial is part of a fixed avatar image, so it does not follow the font scale.
                KitAvatarKind.Person -> KitText(
                    label,
                    style = kitStyle(
                        personInitial(size) / LocalDensity.current.fontScale,
                        FontWeight.SemiBold,
                        theme.text,
                        RfMetrics.lineTitle
                    )
                )
                KitAvatarKind.Agent -> KitIcon(icon, agentGlyph(size), theme.on_agent_av)
                KitAvatarKind.Channel -> KitIcon("hash", agentGlyph(size), theme.secondary)
            }
        }
    }
}

/**
 * A local account's avatar. Its tone is derived from [accountId], so an account looks the same whether its name is known or
 * not (core leaves the name out of an app-locked account's row) and two unnamed accounts are told apart at a glance. The
 * tones are existing theme tokens, not new colours. With a known [name] it shows the initial; without one it shows the
 * person glyph, the one fallback used on every screen (never a letter taken from the placeholder word "Account").
 */
@Composable
fun KitAccountAvatar(
    name: String?,
    accountId: String?,
    size: Float,
    modifier: Modifier = Modifier,
    tag: String? = null,
    imagePath: String? = null
) {
    val theme = LocalRFTheme.current
    val tones = listOf(theme.avatar_person, theme.line_strong, theme.control, theme.secondary)
    val fill = accountId?.let { tones[Math.floorMod(it.hashCode(), tones.size)] } ?: theme.avatar_person
    // The ink is whichever of the text and page tones reads better on the fill, in light and dark themes.
    val ink = if (contrast(fill, theme.text) >= contrast(fill, theme.bg)) theme.text else theme.bg
    val initial = name?.trim()?.takeIf { it.isNotEmpty() }?.let { String(Character.toChars(it.codePointAt(0))) }
    val bitmap = remember(imagePath) {
        if (imagePath.isNullOrBlank()) null else runCatching { BitmapFactory.decodeFile(imagePath)?.asImageBitmap() }.getOrNull()
    }
    Box(
        modifier
            .size(dp(size))
            .kitBackdrop()
            .clip(CircleShape)
            .background(fill)
            .kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else if (initial != null) {
            // The initial is part of a fixed avatar image, so it does not follow the font scale; it keeps the 36 dp avatar's
            // proportion at every size.
            KitText(
                initial,
                style = kitStyle(
                    size * RfMetrics.initial15 / RfMetrics.avatar36 / LocalDensity.current.fontScale,
                    FontWeight.SemiBold,
                    ink,
                    RfMetrics.lineTitle
                )
            )
        } else {
            KitIcon("user-round", size * ACCOUNT_GLYPH, ink)
        }
    }
}

/** The person glyph's share of the avatar. */
private const val ACCOUNT_GLYPH = 0.5f

private fun contrast(a: Color, b: Color): Float {
    val la = a.luminance()
    val lb = b.luminance()
    return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
}
