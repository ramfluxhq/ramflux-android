// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.cards
sealed interface CardsAction {
    data class Visible(
        val value: Boolean
    ) : CardsAction
    data object Refresh : CardsAction
    data object Back : CardsAction
}
