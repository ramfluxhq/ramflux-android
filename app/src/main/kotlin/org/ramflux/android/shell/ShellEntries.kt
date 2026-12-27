// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.shell

import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import org.ramflux.feature.agents.AgentsNavigation
import org.ramflux.feature.agents.api.AgentsRoute
import org.ramflux.feature.appshell.api.MoreRoute
import org.ramflux.feature.appshell.api.NavigationEditorRoute
import org.ramflux.feature.appshell.api.NoticesRoute
import org.ramflux.feature.calls.CallSessionNavigation
import org.ramflux.feature.calls.CallsNavigation
import org.ramflux.feature.calls.api.CallRoute
import org.ramflux.feature.calls.api.CallsRoute
import org.ramflux.feature.cards.CardsNavigation
import org.ramflux.feature.cards.api.CardsRoute
import org.ramflux.feature.chat.ChatNavigation
import org.ramflux.feature.chat.DirectDetailsNavigation
import org.ramflux.feature.chat.MediaStorageNavigation
import org.ramflux.feature.chat.MlsGroupChatNavigation
import org.ramflux.feature.chat.api.ChatRoute
import org.ramflux.feature.chat.api.DirectDetailsRoute
import org.ramflux.feature.chat.api.MediaStorageRoute
import org.ramflux.feature.contacts.ContactsNavigation
import org.ramflux.feature.contacts.api.ContactsRoute
import org.ramflux.feature.contacts.api.ContactsScanRoute
import org.ramflux.feature.contacts.api.StrangersRoute
import org.ramflux.feature.conversations.ConversationsNavigation
import org.ramflux.feature.conversations.api.ConversationsRoute
import org.ramflux.feature.mlsgroups.MlsGroupBansNavigation
import org.ramflux.feature.mlsgroups.MlsGroupCreateNavigation
import org.ramflux.feature.mlsgroups.MlsGroupInfoNavigation
import org.ramflux.feature.mlsgroups.MlsGroupInviteNavigation
import org.ramflux.feature.mlsgroups.MlsGroupMembersNavigation
import org.ramflux.feature.mlsgroups.MlsGroupRequestsNavigation
import org.ramflux.feature.mlsgroups.MlsGroupSettingsNavigation
import org.ramflux.feature.mlsgroups.MlsGroupTransferNavigation
import org.ramflux.feature.mlsgroups.MlsGroupsNavigation
import org.ramflux.feature.mlsgroups.api.MlsGroupBansRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupCreateRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupInfoRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupInvitesRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupMembersRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupRequestsRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupSettingsRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupTransferRoute
import org.ramflux.feature.mlsgroups.api.MlsGroupsRoute
import org.ramflux.feature.onboarding.api.BackupRoute
import org.ramflux.feature.onboarding.api.OnboardingRoute
import org.ramflux.feature.permissions.NotificationPermissionBannerNavigation
import org.ramflux.feature.permissions.PermissionsNavigation
import org.ramflux.feature.permissions.api.PermissionEntry
import org.ramflux.feature.permissions.api.PermissionsRoute
import org.ramflux.feature.settings.SettingsNavigation
import org.ramflux.feature.settings.api.SettingsRoute
import org.ramflux.navigation.LocalPaneRole
import org.ramflux.navigation.LocalShellBottomInset
import org.ramflux.navigation.PaneRole
import org.ramflux.navigation.RoutePolicy
import org.ramflux.navigation.pane
import org.ramflux.push.api.DeliveryRoute
import org.ramflux.push.ui.DeliveryBannerNavigation
import org.ramflux.push.ui.DeliveryNavigation
import org.ramflux.push.ui.rememberPermissionFlowFinished

private const val TAB_AGENTS = 2

/**
 * The application's routing policy. [OnboardingRoute] opens over the whole shell. Account-scoped keys
 * declare themselves through [org.ramflux.navigation.AccountScoped] in their API module.
 */
val SHELL_ROUTE_POLICY = RoutePolicy(isGlobal = { it is OnboardingRoute || it is BackupRoute || it is CallRoute })

/** Production tab entries. Conversations and groups are lists whose chat opens as their detail. */
fun EntryProviderScope<NavKey>.shellEntries(shell: ShellNavigation) {
    val setup = { shell.navigate(OnboardingRoute()) }
    entry<ConversationsRoute>(metadata = pane(PaneRole.LIST)) {
        ConversationsNavigation(
            onBack = shell::back,
            onSetupAccount = setup,
            onOpenChat = { account, conversation, title, group -> shell.openDetail(ChatRoute(account, conversation, group, title)) },
            permissionBanner = {
                NotificationPermissionBannerNavigation({ shell.navigate(PermissionsRoute()) })
                DeliveryBannerNavigation({ shell.navigate(DeliveryRoute) })
            },
            rooted = true,
            onCompose = { shell.navigate(ContactsRoute) },
            onRequests = { shell.navigate(StrangersRoute) }
        )
    }
    entry<MlsGroupsRoute>(metadata = pane(PaneRole.LIST)) {
        MlsGroupsNavigation(
            onBack = shell::back,
            onOpenGroup = { account, groupId -> shell.openDetail(ChatRoute(account, groupId, groupId)) },
            onNewGroup = { account -> shell.navigate(MlsGroupCreateRoute(account)) },
            rooted = true,
            initialJoinLink = shell.pendingJoinLink,
            onInitialJoinLinkConsumed = shell.onConsumeJoinLink,
            onOpenGroupTitled = { account, groupId, name -> shell.openDetail(ChatRoute(account, groupId, groupId, name)) }
        )
    }
    entry<AgentsRoute> {
        AgentsNavigation(
            onBack = shell::back,
            onSetupAccount = setup,
            onChat = { account, conversation -> shell.openDetail(ChatRoute(account, conversation)) },
            rooted = true,
            onAtRoot = { shell.reportAtRoot(TAB_AGENTS, it) }
        )
    }
    entry<MoreRoute> {
        MoreHub(
            shell.shortcuts.order,
            shell.shortcuts.hidden,
            { openMore(it, shell) },
            { shell.navigate(NavigationEditorRoute) },
            { shell.navigate(NoticesRoute) }
        )
    }
    entry<NavigationEditorRoute> {
        NavigationEditor(shell.shortcuts.order, shell.shortcuts.hidden, shell.shortcuts.onOrder, shell.shortcuts.onHidden, shell::back)
    }
    entry<NoticesRoute> { OpenSourceNotices(shell::back) }
    entry<ChatRoute>(metadata = pane(PaneRole.DETAIL, ownsBottomInset = true)) { route ->
        val group = route.groupId
        if (group != null) {
            MlsGroupChatNavigation(
                route.accountId,
                group,
                shell::back,
                onDetails = { shell.navigate(MlsGroupInfoRoute(route.accountId, group)) },
                onInvite = { shell.navigate(MlsGroupInvitesRoute(route.accountId, group)) },
                title = route.title,
                rooted = LocalPaneRole.current == PaneRole.DETAIL,
                onCameraPermission = { shell.navigate(PermissionsRoute(PermissionEntry.CAMERA_PHOTO)) },
                onMicrophonePermission = { shell.navigate(PermissionsRoute(PermissionEntry.MICROPHONE)) },
                bottomInset = LocalShellBottomInset.current
            )
        } else {
            ChatNavigation(
                route.accountId,
                route.conversationId,
                shell::back,
                groupId = null,
                title = route.title,
                rooted = LocalPaneRole.current == PaneRole.DETAIL,
                onDetails = { shell.navigate(DirectDetailsRoute(route.accountId, route.conversationId, route.title)) },
                onCall = { shell.navigate(CallRoute(route.accountId, route.conversationId)) },
                onVideoCall = { shell.navigate(CallRoute(route.accountId, route.conversationId, video = true)) },
                onCameraPermission = { shell.navigate(PermissionsRoute(PermissionEntry.CAMERA_PHOTO)) },
                onMicrophonePermission = { shell.navigate(PermissionsRoute(PermissionEntry.MICROPHONE)) },
                onStorage = { shell.navigate(MediaStorageRoute(route.accountId)) },
                onJoinGroupLink = { link -> shell.joinGroupLink(route.accountId, link) },
                bottomInset = LocalShellBottomInset.current
            )
        }
    }
    entry<DirectDetailsRoute> { route ->
        DirectDetailsNavigation(
            route.accountId,
            route.conversationId,
            route.title,
            onBack = shell::back
        )
    }
    entry<MlsGroupCreateRoute> { route ->
        MlsGroupCreateNavigation(
            route.accountId,
            onBack = shell::back,
            onCreated = { groupId ->
                shell.back()
                shell.openDetail(ChatRoute(route.accountId, groupId, groupId))
            }
        )
    }
    entry<MlsGroupInvitesRoute> { route ->
        MlsGroupInviteNavigation(route.accountId, route.groupId, route.fromCreate, onBack = shell::back)
    }
    entry<MlsGroupInfoRoute> { route ->
        MlsGroupInfoNavigation(
            route.accountId,
            route.groupId,
            onBack = shell::back,
            onInvites = { shell.navigate(MlsGroupInvitesRoute(route.accountId, route.groupId)) },
            onMembers = { shell.navigate(MlsGroupMembersRoute(route.accountId, route.groupId)) },
            onRequests = { shell.navigate(MlsGroupRequestsRoute(route.accountId, route.groupId)) },
            onSettings = { shell.navigate(MlsGroupSettingsRoute(route.accountId, route.groupId)) },
            onBans = { shell.navigate(MlsGroupBansRoute(route.accountId, route.groupId)) },
            onTransfer = { shell.navigate(MlsGroupTransferRoute(route.accountId, route.groupId)) }
        )
    }
    entry<MlsGroupBansRoute> { route ->
        MlsGroupBansNavigation(route.accountId, route.groupId, onBack = shell::back)
    }
    entry<MlsGroupTransferRoute> { route ->
        MlsGroupTransferNavigation(route.accountId, route.groupId, onBack = shell::back)
    }
    entry<MlsGroupMembersRoute> { route ->
        MlsGroupMembersNavigation(route.accountId, route.groupId, onBack = shell::back)
    }
    entry<MlsGroupRequestsRoute> { route ->
        MlsGroupRequestsNavigation(route.accountId, route.groupId, onBack = shell::back)
    }
    entry<MlsGroupSettingsRoute> { route ->
        MlsGroupSettingsNavigation(route.accountId, route.groupId, onBack = shell::back)
    }
    entry<MediaStorageRoute> { route -> MediaStorageNavigation(route.accountId, shell::back) }
    entry<CallRoute> { route ->
        CallSessionNavigation(
            route.accountId,
            route.conversationId,
            route.callId,
            shell::back,
            onMicrophonePermission = { shell.navigate(PermissionsRoute(PermissionEntry.MICROPHONE)) },
            video = route.video,
            onCameraPermission = { shell.navigate(PermissionsRoute(PermissionEntry.CAMERA_PHOTO)) }
        )
    }
    entry<ContactsRoute> {
        ContactsNavigation(
            shell::back,
            setup,
            onChat = { account, conversation -> shell.openDetail(ChatRoute(account, conversation)) },
            onCall = { account, conversation -> shell.navigate(CallRoute(account, conversation)) }
        )
    }
    entry<StrangersRoute> {
        ContactsNavigation(
            shell::back,
            setup,
            onChat = { account, conversation -> shell.openDetail(ChatRoute(account, conversation)) },
            onCall = { account, conversation -> shell.navigate(CallRoute(account, conversation)) },
            initialStrangers = true
        )
    }
    entry<ContactsScanRoute> {
        ContactsNavigation(
            shell::back,
            setup,
            onChat = { account, conversation -> shell.openDetail(ChatRoute(account, conversation)) },
            onCall = { account, conversation -> shell.navigate(CallRoute(account, conversation)) },
            initialScan = true
        )
    }
    entry<CallsRoute> {
        CallsNavigation(
            shell::back,
            setup,
            onOpenCall = { account, call -> shell.navigate(CallRoute(account, callId = call)) },
            onCallAgain = { account, conversation -> shell.navigate(CallRoute(account, conversation)) }
        )
    }
    entry<CardsRoute> { CardsNavigation(shell::back) }
    entry<PermissionsRoute> { route ->
        val finished = rememberPermissionFlowFinished()
        PermissionsNavigation(route, {
            finished()
            shell.back()
        })
    }
    entry<DeliveryRoute> { DeliveryNavigation(shell::back) }
    entry<SettingsRoute> {
        SettingsNavigation(
            shell::back,
            setup,
            { shell.navigate(OnboardingRoute(openConnection = true)) },
            onPermissions = { shell.navigate(PermissionsRoute()) },
            onDelivery = { shell.navigate(DeliveryRoute) },
            onBackup = { shell.navigate(BackupRoute()) },
            onStorage = { account -> shell.navigate(MediaStorageRoute(account)) },
            onRecover = { account -> shell.navigate(OnboardingRoute(recoverId = account)) },
            onScanContact = { shell.navigate(ContactsScanRoute) }
        )
    }
}

private fun openMore(id: String, shell: ShellNavigation) {
    when (id) {
        "contacts" -> shell.navigate(ContactsRoute)
        "calls" -> shell.navigate(CallsRoute)
        "accounts" -> shell.navigate(OnboardingRoute())
        "permissions" -> shell.navigate(PermissionsRoute())
        "settings" -> shell.navigate(SettingsRoute)
        else -> Unit
    }
}
