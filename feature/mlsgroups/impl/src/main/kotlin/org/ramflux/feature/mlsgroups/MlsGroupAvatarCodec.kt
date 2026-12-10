// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import org.ramflux.data.AvatarImageCodec

/**
 * Encodes a picked group avatar image into a static square PNG matching Core's `group.avatar.set` contract:
 * MIME `image/png`, static square `64..512 px`, `<= 40,960` bytes.
 */
object MlsGroupAvatarCodec {
    const val MIN_PX = AvatarImageCodec.MIN_PX
    const val MAX_PX = AvatarImageCodec.MAX_PX
    const val MAX_BYTES = AvatarImageCodec.MAX_BYTES
    const val MIME = AvatarImageCodec.MIME

    /** Center-crops and scales [inputBytes] down until the PNG fits within [MAX_BYTES] and 64..512 px. */
    fun encodeSquarePng(inputBytes: ByteArray): ByteArray? = AvatarImageCodec.encodeSquarePng(inputBytes)
}
