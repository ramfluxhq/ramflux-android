// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts.api
import androidx.navigation3.runtime.NavKey
import org.ramflux.navigation.AccountScoped
import kotlinx.serialization.Serializable
@Serializable data object ContactsRoute : NavKey, AccountScoped

@Serializable data object StrangersRoute : NavKey, AccountScoped

@Serializable data object ContactsScanRoute : NavKey, AccountScoped
