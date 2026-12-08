// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings.api
import androidx.navigation3.runtime.NavKey
import org.ramflux.navigation.AccountScoped
import kotlinx.serialization.Serializable
@Serializable data object SettingsRoute : NavKey, AccountScoped
