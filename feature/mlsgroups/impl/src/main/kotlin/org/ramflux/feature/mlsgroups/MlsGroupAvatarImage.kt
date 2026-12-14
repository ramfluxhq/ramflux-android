// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind

/** Renders a local group PNG avatar when available, falling back to the standard initials avatar. */
@Composable
internal fun MlsGroupAvatarImage(path: String?, name: String, size: Float, modifier: Modifier = Modifier, tag: String? = null) {
    val modified = if (path.isNullOrBlank()) 0L else runCatching { File(path).lastModified() }.getOrDefault(0L)
    val bitmap by produceState<ImageBitmap?>(null, path, modified) {
        value = if (path.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    val image = bitmap
    if (image != null) {
        val mod = modifier.size(size.dp).clip(CircleShape).let { if (tag != null) it.testTag(tag) else it }
        Image(
            bitmap = image,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = mod
        )
    } else {
        val mod = if (tag != null) modifier.testTag(tag) else modifier
        KitAvatar(name, size, KitAvatarKind.Channel, mod)
    }
}
