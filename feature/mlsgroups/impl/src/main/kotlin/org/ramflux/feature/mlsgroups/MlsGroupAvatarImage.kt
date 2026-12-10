// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind

/** Renders a local group PNG avatar when available, falling back to the standard initials avatar. */
@Composable
internal fun MlsGroupAvatarImage(path: String?, name: String, size: Float, modifier: Modifier = Modifier, tag: String? = null) {
    val bitmap = remember(path) {
        if (path.isNullOrBlank()) null else runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
    }
    if (bitmap != null) {
        val mod = modifier.size(size.dp).clip(CircleShape).let { if (tag != null) it.testTag(tag) else it }
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = mod
        )
    } else {
        val mod = if (tag != null) modifier.testTag(tag) else modifier
        KitAvatar(name, size, KitAvatarKind.Channel, mod)
    }
}
