// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups.api

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
import org.ramflux.navigation.AccountScoped

/** The MLS groups list. */
@Serializable data object MlsGroupsRoute : NavKey

/** Opens the MLS groups list with the Join sheet prefilled with [link] (verbatim, never logged). */
@Serializable data class MlsGroupsJoinRoute(val link: String) : NavKey {
    override fun toString() = "MlsGroupsJoinRoute(<redacted>)"
}

/** The create-group form. */
@Serializable data class MlsGroupCreateRoute(val accountId: String) : NavKey, AccountScoped

/** The invite panel of one MLS group. */
@Serializable data class MlsGroupInvitesRoute(val accountId: String, val groupId: String, val fromCreate: Boolean = false) : NavKey, AccountScoped

/** The info page of one MLS group. */
@Serializable data class MlsGroupInfoRoute(val accountId: String, val groupId: String) : NavKey, AccountScoped

/** The member list of one MLS group. */
@Serializable data class MlsGroupMembersRoute(val accountId: String, val groupId: String) : NavKey, AccountScoped

/** The join requests of one approval group (owner or admin). */
@Serializable data class MlsGroupRequestsRoute(val accountId: String, val groupId: String) : NavKey, AccountScoped

/** The settings (name and approval) of one MLS group (owner or admin). */
@Serializable data class MlsGroupSettingsRoute(val accountId: String, val groupId: String) : NavKey, AccountScoped

/** The banned members list of one MLS group (owner or admin, backed by `group.bans.list`). */
@Serializable data class MlsGroupBansRoute(val accountId: String, val groupId: String) : NavKey, AccountScoped

/** The ownership transfer picker of one MLS group (owner only). */
@Serializable data class MlsGroupTransferRoute(val accountId: String, val groupId: String) : NavKey, AccountScoped
