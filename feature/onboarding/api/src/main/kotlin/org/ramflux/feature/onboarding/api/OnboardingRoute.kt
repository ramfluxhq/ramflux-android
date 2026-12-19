// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding.api
import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
/** [openAdd] opens the welcome page with the setup choices shown (a lock page's "Add another account"). */
@Serializable data class OnboardingRoute(
    val openCreate: Boolean = false,
    val unlockId: String = "",
    val recoverId: String = "",
    val openAdd: Boolean = false,
    val openConnection: Boolean = false,
    val openPair: Boolean = false,
    val openRecover: Boolean = false,
    val openDeleteWithRecovery: Boolean = false
) : NavKey
