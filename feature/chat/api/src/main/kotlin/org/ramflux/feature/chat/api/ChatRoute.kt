// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat.api
import androidx.navigation3.runtime.NavKey
import org.ramflux.navigation.AccountScoped
import kotlinx.serialization.Serializable
/** One conversation. [title] is the list row's title, shown until the chat reads its own header. */
@Serializable data class ChatRoute(
    val accountId: String,
    val conversationId: String,
    val groupId: String? = null,
    val title: String? = null
) : NavKey, AccountScoped

/** Details page for a 1:1 direct conversation (pushed on Navigation3 with native predictive back). */
@Serializable data class DirectDetailsRoute(
    val accountId: String,
    val conversationId: String,
    val title: String? = null
) : NavKey, AccountScoped
