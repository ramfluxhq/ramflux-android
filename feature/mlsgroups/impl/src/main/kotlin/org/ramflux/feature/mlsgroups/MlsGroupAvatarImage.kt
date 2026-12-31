// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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

/**
 * Renders a local group PNG avatar when available, keyed by both [path] and [avatarId] so replacing an avatar
 * at the same local file path invalidates the previous decoded bitmap immediately.
 */
@Composable
internal fun MlsGroupAvatarImage(
    path: String?,
    name: String,
    size: Float,
    modifier: Modifier = Modifier,
    tag: String? = null,
    avatarId: String? = null
) {
    val cleanPath = path?.takeIf { it.isNotBlank() }
    val cleanId = avatarId?.takeIf { it.isNotBlank() }
    val modified = if (cleanPath == null) 0L else runCatching { File(cleanPath).lastModified() }.getOrDefault(0L)
    val bitmap by produceState<ImageBitmap?>(null, cleanPath, cleanId, modified) {
        value = if (cleanPath == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(cleanPath)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    val image = bitmap
    val containerMod = Modifier
        .size(size.dp)
        .clip(CircleShape)
        .then(modifier)
        .let { if (tag != null) it.testTag(tag) else it }
    Box(modifier = containerMod) {
        if (image != null) {
            key(cleanId, cleanPath) {
                Image(
                    bitmap = image,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        } else {
            KitAvatar(name, size, KitAvatarKind.Channel)
        }
    }
}
