// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.ramflux.data.shortAccountId
import org.ramflux.designsystem.kit.KitAccountIdentity
import org.ramflux.feature.onboarding.impl.R

/**
 * The account a lock, recovery or remove screen acts on (D-2): the avatar initial, the display name as the title line, the
 * short id line of [accountId] under it in the monospaced face (the picker-row format, at most eight characters, never the
 * full id), then [status] ("Locked" on the lock page). A name that could not be read is the neutral word
 * "Account" with the person glyph, never "Unknown" and never an id; the avatar tone comes from the account id, so two locked
 * accounts without a known name are told apart by it and by the short id line.
 */
@Composable
internal fun AccountIdentity(
    name: String?,
    modifier: Modifier = Modifier,
    status: String? = null,
    accountId: String? = null,
    nameTag: String = "account-identity-name",
    statusTag: String? = null,
    large: Boolean = true
) {
    val known = name?.takeIf { it.isNotBlank() }
    KitAccountIdentity(
        known ?: stringResource(R.string.ui_account_name_fallback),
        known,
        accountId,
        accountId?.let(::shortAccountId),
        modifier,
        status = status,
        nameTag = nameTag,
        statusTag = statusTag,
        large = large
    )
}
