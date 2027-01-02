// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat
import androidx.activity.compose.BackHandler
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import org.ramflux.data.ChatReaction
import org.ramflux.data.IdentityReviewError
import org.ramflux.data.IdentityState
import org.ramflux.data.VoiceTranscriptUiState
import org.ramflux.designsystem.Bidi
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitActionTone
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitBubble
import org.ramflux.designsystem.kit.KitBubbleKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitChatHeader
import org.ramflux.designsystem.kit.KitConfirmDialog
import org.ramflux.designsystem.kit.KitContextMenu
import org.ramflux.designsystem.kit.KitDateChip
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitFailedMark
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitIdentityChangeSheet
import org.ramflux.designsystem.kit.KitIdentityNotice
import org.ramflux.designsystem.kit.KitMenuEntry
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitModalSheet
import org.ramflux.designsystem.kit.KitNotepadAvatar
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSecurityWarning
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTextAction
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.KitUnreadDivider
import org.ramflux.designsystem.kit.KitWarningTone
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitBubbleCap
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.render
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R
import org.ramflux.media.AnimationSlots
import org.ramflux.media.LocalAnimationSlots

/**
 * The chat screen renders [state] and emits [ChatAction] only. It fills the space the caller gives it: it
 * applies no window insets and no width cap, so a shell or pane scene owns both. [rooted] hides the back
 * control when the chat is the detail pane beside its list. [clock] decides "today" for the date chips.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatState,
    onAction: (ChatAction) -> Unit,
    modifier: Modifier = Modifier,
    rooted: Boolean = false,
    clock: Clock = Clock.systemDefaultZone(),
    showDetails: Boolean = false,
    showCall: Boolean = false,
    showVideoCall: Boolean = false,
    showCamera: Boolean = false,
    bottomInset: WindowInsets = WindowInsets(0),
    showStorage: Boolean = false,
    onMicrophonePermission: (() -> Unit)? = null
) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    val stamps = rememberStamps(clock)
    val selected = state.selectedId?.let { id -> state.rows.firstOrNull { it.id == id } as? MessageItem }
    val selectedCard = state.selectedId?.let { id ->
        (state.rows.firstOrNull { it.id == id } as? CardItem)?.takeIf { state.mls == null && !it.messageId.isNullOrBlank() }
    }
    // Bubble bounds relative to this box, captured on long press so the actions attach to the pressed bubble.
    val anchors = remember { BubbleAnchors() }
    var attachMenu by remember { mutableStateOf(false) }
    var expressionTrayOpen by remember { mutableStateOf(false) }
    var reactionDetailsTarget by remember { mutableStateOf<List<ReactionCount>?>(null) }
    val appLockCovered = LocalAppLockCovered.current
    // The attach menu and expression tray open at the bottom edge: the keyboard is closed first, or it would cover them.
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(
        appLockCovered,
        state.canSend,
        state.mls?.readOnly,
        state.mls?.limitedUntil,
        state.pendingTaskConfirm,
        state.confirmClearNotepad
    ) {
        if (appLockCovered || !state.canSend || state.mls?.readOnly != null || state.mls?.limitedUntil != null) {
            expressionTrayOpen = false
        }
        if (appLockCovered) {
            reactionDetailsTarget = null
            if (state.pendingTaskConfirm != null) onAction(ChatAction.TaskDismissConfirm)
            if (state.confirmClearNotepad) onAction(ChatAction.DismissClearNotepad)
        }
        if (state.mls?.readOnly != null || state.mls?.limitedUntil != null) {
            keyboard?.hide()
            focus.clearFocus()
        }
    }
    val overlayBlocksInput = selected != null ||
        selectedCard != null ||
        reactionDetailsTarget != null ||
        state.confirmClearNotepad ||
        state.mls?.confirmDelete == true ||
        state.mls?.confirmSkip == true ||
        state.mls?.confirmVoid == true ||
        state.pendingTaskConfirm != null ||
        state.gallery != null ||
        state.forward != null
    LaunchedEffect(overlayBlocksInput) {
        if (overlayBlocksInput) {
            keyboard?.hide()
            focus.clearFocus()
        }
    }
    var focusSnapToken by remember { mutableIntStateOf(0) }
    var chatMenu by remember { mutableStateOf(false) }
    var selectTextContent by remember { mutableStateOf<String?>(null) }
    // Animated images share two playing slots per chat (media design 4.2).
    val slots = remember { AnimationSlots() }
    val voicePlayback = rememberVoiceNotePlaybackCoordinator(state.conversationId, state.rows, onAction)
    CompositionLocalProvider(
        LocalAnimationSlots provides slots,
        LocalVoiceNotePlayback provides voicePlayback
    ) {
        BoxWithConstraints(modifier.fillMaxSize().background(theme.bg).onGloballyPositioned { anchors.root = it }) {
            val maxTrayHeight = (maxHeight * TRAY_MAX_FRACTION).coerceAtLeast(TRAY_MIN_HEIGHT.dp)
            Column(Modifier.fillMaxSize()) {
                ChatHeader(state, rooted, onAction, showCall, showVideoCall, showDetails) { chatMenu = true }
                state.headerProblem?.let { problem ->
                    KitTipBar(problem.render(), "circle-alert", Modifier.padding(horizontal = gap.dp, vertical = (gap * .5f).dp))
                }
                if (state.groupId == null && state.identityState == IdentityState.CHANGED) {
                    IdentityBanner(state, onAction)
                }
                if (state.queued) {
                    KitTipBar(
                        stringResource(R.string.chat_offline_notice),
                        "wifi-off",
                        Modifier.padding(horizontal = gap.dp, vertical = (gap * .5f).dp).testTag("chat-offline")
                    )
                }
                val mls = state.mls
                if (mls != null) {
                    if (mls.syncing && mls.catchUp == null && mls.readOnly == null) {
                        KitTipBar(
                            stringResource(R.string.group_chat_state_syncing),
                            "refresh-cw",
                            Modifier.padding(horizontal = gap.dp, vertical = (gap * .5f).dp),
                            tag = "mls-syncing"
                        )
                    }
                    mls.catchUp?.let { MlsCatchUpBanner(it, onAction) }
                    MlsWarningBanners(mls, onAction)
                }
                val inlineMention = mls?.mention?.takeIf {
                    it.rows.isNotEmpty() && mls.readOnly == null && mls.limitedUntil == null && state.canSend
                }
                if (mls == null) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        TimelineBody(state, stamps, anchors, focusSnapToken, onAction) { reactionDetailsTarget = it }
                    }
                } else {
                    // An MLS group chat: pull to refresh calls `group.refresh`.
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        PullToRefreshBox(
                            isRefreshing = mls.refreshing,
                            onRefresh = { onAction(ChatAction.Refresh) },
                            modifier = Modifier.fillMaxSize()
                        ) {
                            Box(Modifier.fillMaxSize()) {
                                TimelineBody(state, stamps, anchors, focusSnapToken, onAction) { reactionDetailsTarget = it }
                            }
                        }
                        if (inlineMention != null) {
                            MlsInlineMentionOverlay(
                                sheet = inlineMention,
                                onAction = onAction,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .padding(horizontal = (gap * HALF).dp, vertical = (gap * QUARTER).dp)
                            )
                        }
                    }
                }
                if (mls?.trimmed == true) {
                    KitButton(
                        stringResource(R.string.group_chat_jump_newest),
                        { onAction(ChatAction.JumpToNewest) },
                        Modifier.fillMaxWidth().padding(horizontal = gap.dp, vertical = (gap * .5f).dp),
                        kind = KitButtonKind.Secondary,
                        tag = "mls-jump-newest"
                    )
                }
                if (state.agentApprovals.isNotEmpty()) {
                    InlineAgentApprovalsSection(state.agentApprovals, onAction)
                }
                Notices(state, onAction)
                mls?.notice?.let {
                    KitTipBar(
                        groupDeliveryText(it),
                        if (it.reason == GroupReason.SYNC_BUSY) "refresh-cw" else "circle-alert",
                        Modifier.padding(horizontal = gap.dp, vertical = (gap * .5f).dp),
                        tag = "mls-notice"
                    )
                }
                if (mls != null && mls.readOnly == null) MlsComposerLines(mls)
                if (state.sendBlocked && state.identityState == IdentityState.CHANGED) IdentityComposerPrompt(state, onAction)
                when {
                    mls?.readOnly != null -> KitTipBar(
                        when (mls.readOnly) {
                            GroupReadOnly.LEFT -> stringResource(R.string.group_state_left)
                            GroupReadOnly.REMOVED -> stringResource(R.string.group_state_removed)
                            GroupReadOnly.BANNED -> stringResource(R.string.group_state_banned)
                            GroupReadOnly.NOT_MEMBER -> stringResource(R.string.group_chat_error_not_member)
                            GroupReadOnly.DISSOLVED -> mls.dissolvedBy?.let {
                                stringResource(R.string.group_state_dissolved_by, it)
                            } ?: stringResource(R.string.group_state_dissolved)
                        },
                        "info",
                        Modifier.windowInsetsPadding(bottomInset).padding(horizontal = gap.dp, vertical = (gap * .5f).dp),
                        tag = "mls-readonly"
                    )
                    mls?.limitedUntil != null -> KitTipBar(
                        groupDeliveryText(GroupDelivery(GroupDeliveryKind.NOT_SENT, GroupReason.RATE_LIMITED, mls.limitedUntil)),
                        "info",
                        Modifier.windowInsetsPadding(bottomInset).padding(horizontal = gap.dp, vertical = (gap * .5f).dp),
                        tag = "mls-limited"
                    )
                    else -> {
                        val showExpressionTray = expressionTrayOpen && state.canSend
                        ChatVoiceComposerSection(
                            state = state,
                            onAction = onAction,
                            bottomInset = if (showExpressionTray) WindowInsets(0) else bottomInset,
                            expressionOpen = showExpressionTray,
                            onToggleExpression = {
                                if (expressionTrayOpen) {
                                    expressionTrayOpen = false
                                } else {
                                    keyboard?.hide()
                                    focus.clearFocus()
                                    attachMenu = false
                                    expressionTrayOpen = true
                                }
                            },
                            onInputFocused = {
                                expressionTrayOpen = false
                                focusSnapToken++
                            },
                            onAttach = {
                                expressionTrayOpen = false
                                keyboard?.hide()
                                focus.clearFocus()
                                attachMenu = true
                            },
                            onPausePlayback = { voicePlayback.pauseAll() },
                            onMicrophonePermission = onMicrophonePermission
                        )
                        if (showExpressionTray) {
                            ChatExpressionTray(
                                bottomInset = bottomInset,
                                onSticker = { packId, stickerId -> onAction(ChatAction.SendSticker(packId, stickerId)) },
                                onEmoji = { emoji -> onAction(ChatAction.Draft(state.draft + emoji)) },
                                onClose = { expressionTrayOpen = false },
                                enabled = !state.sending,
                                maxHeight = maxTrayHeight
                            )
                        }
                    }
                }
            }
            val undoRow = state.mls?.voidableRowId?.takeIf { it == state.selectedId }
            if (undoRow != null && selected != null) MlsVoidActionSheet(selected, bottomInset, onAction)
            if (selected != null && undoRow == null && actionsFor(selected, state.mls != null, state.isNotepad).isNotEmpty()) {
                val bubbleCap = kitBubbleCap(maxWidth)
                MessageActions(selected, state, stamps, anchors.pressed, bubbleCap, bottomInset, onAction) { text ->
                    selectTextContent = text
                }
            }
            if (selectedCard != null) {
                val bubbleCap = kitBubbleCap(maxWidth)
                CardMessageActions(selectedCard, state.isNotepad, anchors.pressed, bubbleCap, bottomInset, onAction)
            }
            reactionDetailsTarget?.let { detailsReactions ->
                ChatReactionDetailsSheet(
                    reactions = detailsReactions,
                    reactorDirectory = state.reactorDirectory,
                    selfPrincipals = state.selfPrincipals,
                    onDismiss = { reactionDetailsTarget = null }
                )
            }
            if (attachMenu) {
                AttachMenu(showCamera, onAction) { attachMenu = false }
            }
            selectTextContent?.let { text ->
                SelectTextSheet(text) { selectTextContent = null }
            }
            state.viewer?.let { Viewer(it, state.viewerPosition, bottomInset, onAction, state.viewerStream) }
            if (state.confirmClearNotepad) {
                KitConfirmDialog(
                    title = stringResource(R.string.notepad_clear_confirm_title),
                    body = stringResource(R.string.notepad_clear_confirm_body),
                    confirm = stringResource(R.string.notepad_clear_action),
                    dismiss = stringResource(R.string.ui_cancel),
                    onConfirm = { onAction(ChatAction.ConfirmClearNotepad) },
                    onDismiss = { onAction(ChatAction.DismissClearNotepad) },
                    tag = "notepad-clear-confirm",
                    destructive = true,
                    busy = state.clearingNotepad
                )
            }
            if (state.cancelSend != null) {
                // Cancelling a send the SDK is already uploading deletes it for everyone.
                org.ramflux.designsystem.kit.KitConfirmDialog(
                    stringResource(R.string.chat_cancel_send_title),
                    stringResource(R.string.chat_cancel_send_body),
                    stringResource(R.string.chat_cancel_send_confirm),
                    stringResource(R.string.chat_cancel_send_keep),
                    { onAction(ChatAction.ConfirmCancelSend) },
                    { onAction(ChatAction.DismissCancelSend) },
                    tag = "cancel-send",
                    destructive = true
                )
            }
            state.confirmDelete?.let { ask ->
                // A message delete is confirmed first, with the copy of its own scope.
                val everyone = ask.scope == org.ramflux.data.MessageDeleteScope.EVERYONE
                org.ramflux.designsystem.kit.KitConfirmDialog(
                    stringResource(if (everyone) R.string.chat_delete_everyone_title else R.string.chat_delete_me_title),
                    stringResource(if (everyone) R.string.chat_delete_everyone_body else R.string.chat_delete_me_body),
                    stringResource(if (everyone) R.string.ui_delete_for_everyone else R.string.ui_delete_for_me),
                    stringResource(R.string.ui_cancel),
                    { onAction(ChatAction.ConfirmDelete) },
                    { onAction(ChatAction.DismissDelete) },
                    tag = "delete-message",
                    destructive = true
                )
            }
            if (state.removeSend != null) {
                // Giving up an undecided delete for everyone: local only, so it is confirmed first.
                org.ramflux.designsystem.kit.KitConfirmDialog(
                    stringResource(R.string.chat_remove_from_phone_title),
                    stringResource(R.string.chat_remove_from_phone_body),
                    stringResource(R.string.chat_remove),
                    stringResource(R.string.ui_cancel),
                    { onAction(ChatAction.ConfirmRemove) },
                    { onAction(ChatAction.DismissRemove) },
                    tag = "remove-send",
                    destructive = true
                )
            }
            if (chatMenu) ChatMenu(showDetails, showStorage, state.mls != null, state.isNotepad, onAction) { chatMenu = false }
            if (state.mls?.confirmDelete == true) GroupDeleteConfirm(bottomInset, onAction)
            if (state.mls?.confirmSkip == true) MlsSkipDialog(bottomInset, onAction)
            if (state.mls?.confirmVoid == true) MlsVoidDialog(bottomInset, onAction)
            state.mls?.confirmResetAgent?.let { agentName ->
                org.ramflux.designsystem.kit.KitConfirmDialog(
                    stringResource(R.string.group_agent_reset_title, agentName),
                    stringResource(R.string.group_agent_reset_body, agentName),
                    stringResource(R.string.group_agent_reset_confirm),
                    stringResource(R.string.ui_cancel),
                    { onAction(ChatAction.MlsConfirmResetAgent) },
                    { onAction(ChatAction.MlsCancelResetAgent) },
                    tag = "mls-reset-agent",
                    destructive = true
                )
            }
            state.pendingTaskConfirm?.let { confirm -> TaskConfirmDialog(confirm, onAction) }
            state.gallery?.let { Gallery(it, bottomInset, onAction) }
            state.preview?.let { SendPreviewSheet(it, bottomInset, onAction) }
            state.forward?.let { ForwardChooser(it, bottomInset, onAction) }
            state.review?.let { sheet ->
                KitIdentityChangeSheet(
                    name = state.peerName.orEmpty(),
                    username = sheet.username,
                    ai = sheet.aiFlag,
                    accepting = sheet.accepting,
                    waiting = sheet.newAnchor == null,
                    notice = when (sheet.error) {
                        IdentityReviewError.ALREADY_HANDLED -> KitIdentityNotice.AlreadyHandled
                        IdentityReviewError.CHANGED_AGAIN -> KitIdentityNotice.ChangedAgain
                        IdentityReviewError.FAILED -> KitIdentityNotice.Failed
                        null -> null
                    },
                    onAccept = { onAction(ChatAction.AcceptIdentity) },
                    onLater = { onAction(ChatAction.LaterIdentity) }
                )
            }
        }
    }
}

/** The empty state or the timeline; the same body for every chat. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.TimelineBody(
    state: ChatState,
    stamps: Stamps,
    anchors: BubbleAnchors,
    focusSnapToken: Int,
    onAction: (ChatAction) -> Unit,
    onOpenReactionDetails: (List<ReactionCount>) -> Unit
) {
    if (state.rows.isEmpty()) {
        EmptyTimeline(state, onAction, Modifier.align(Alignment.Center))
    } else {
        key(state.conversationId) {
            Timeline(state, stamps, anchors, focusSnapToken, onAction, onOpenReactionDetails)
        }
    }
}

@Composable
private fun InlineAgentApprovalsSection(approvals: List<InlineAgentApprovalUi>, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val gap = theme.gap
    val cardShape = RoundedCornerShape(theme.radius_card.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = gap.dp, vertical = (gap * QUARTER).dp),
        verticalArrangement = Arrangement.spacedBy((gap * HALF).dp)
    ) {
        approvals.forEach { approval ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .border(INLINE_APPROVAL_HAIRLINE.dp, theme.line_soft, cardShape)
                    .background(theme.surface_white, cardShape)
                    .padding((gap * INLINE_APPROVAL_PAD_SCALE).dp)
                    .testTag("chat-agent-approval-" + approval.approvalId),
                verticalArrangement = Arrangement.spacedBy((gap * QUARTER).dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy((gap * HALF).dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    KitIcon("shield-alert", INLINE_APPROVAL_ICON, theme.warning)
                    KitText(
                        stringResource(R.string.chat_task_approval_title),
                        modifier = Modifier.weight(1f),
                        style = kitStyle(
                            theme.size_secondary,
                            androidx.compose.ui.text.font.FontWeight.SemiBold,
                            theme.text,
                            SELECT_TEXT_LINE
                        )
                    )
                    org.ramflux.designsystem.kit.KitStatusPill(
                        stringResource(R.string.chat_task_approval_status_pending),
                        org.ramflux.designsystem.kit.KitStatusTone.Warning
                    )
                }
                if (approval.tool.isNotBlank()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy((gap * QUARTER).dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        KitMeta(stringResource(R.string.chat_task_approval_tool))
                        UntrustedText(
                            approval.tool,
                            kind = UntrustedKind.Name,
                            style = org.ramflux.designsystem.kit.kitMonoStyle(
                                theme.size_meta,
                                theme.text,
                                androidx.compose.ui.text.font.FontWeight.Medium,
                                SELECT_TEXT_LINE
                            )
                        )
                    }
                }
                if (approval.preview.isNotBlank()) {
                    // The command or scope preview is a mono code block (A8).
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(theme.surface, RoundedCornerShape(theme.radius_md.dp))
                            .padding(horizontal = (gap * HALF).dp, vertical = (gap * QUARTER).dp)
                    ) {
                        UntrustedText(
                            approval.preview,
                            kind = UntrustedKind.Excerpt,
                            // Never truncated: the person approves exactly what is shown.
                            style = org.ramflux.designsystem.kit.kitMonoStyle(theme.size_meta, theme.text, line = SELECT_TEXT_LINE)
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = (gap * QUARTER).dp),
                    horizontalArrangement = Arrangement.spacedBy((gap * HALF).dp)
                ) {
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            label = stringResource(R.string.chat_task_approval_approve),
                            onClick = { onAction(ChatAction.AgentApprovalDecide(approval.approvalId, approve = true)) },
                            modifier = Modifier.fillMaxWidth(),
                            kind = KitButtonKind.Primary,
                            size = KitButtonSize.Card,
                            tag = "chat-agent-approval-approve-" + approval.approvalId,
                            tagTarget = true
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        KitButton(
                            label = stringResource(R.string.chat_task_approval_deny),
                            onClick = { onAction(ChatAction.AgentApprovalDecide(approval.approvalId, approve = false)) },
                            modifier = Modifier.fillMaxWidth(),
                            kind = KitButtonKind.Secondary,
                            size = KitButtonSize.Card,
                            tag = "chat-agent-approval-deny-" + approval.approvalId,
                            tagTarget = true
                        )
                    }
                }
            }
        }
    }
}

/** The identity banner (board B10 look): shown while the peer's identity is changed. It has no dismiss; only a review ends it. */
@Composable
private fun IdentityBanner(state: ChatState, onAction: (ChatAction) -> Unit) {
    val gap = LocalRFTheme.current.gap
    Column(
        Modifier.fillMaxWidth().padding(horizontal = gap.dp, vertical = (gap * .5f).dp).testTag("identity-banner"),
        verticalArrangement = Arrangement.spacedBy((gap * .5f).dp)
    ) {
        KitSecurityWarning(
            stringResource(R.string.identity_state_changed),
            uiText(R.string.identity_changed_banner, UiText.Untrusted(state.peerName.orEmpty())).render(),
            KitWarningTone.Warning
        )
        KitButton(
            stringResource(R.string.identity_changed_review),
            { onAction(ChatAction.ReviewIdentity) },
            kind = KitButtonKind.Secondary,
            tag = "identity-review"
        )
    }
}

/** Above the composer after `identity_change_pending`: the message is kept as a failed bubble and is never sent again by itself. */
@Composable
private fun IdentityComposerPrompt(state: ChatState, onAction: (ChatAction) -> Unit) {
    val gap = LocalRFTheme.current.gap
    Column(
        Modifier.fillMaxWidth().padding(horizontal = gap.dp, vertical = (gap * .5f).dp).testTag("identity-composer-prompt"),
        verticalArrangement = Arrangement.spacedBy((gap * .5f).dp)
    ) {
        KitSecurityWarning(
            stringResource(R.string.identity_state_changed),
            uiText(R.string.identity_send_blocked, UiText.Untrusted(state.peerName.orEmpty())).render(),
            KitWarningTone.Warning
        )
        KitButton(
            stringResource(R.string.identity_changed_review),
            { onAction(ChatAction.ReviewIdentity) },
            kind = KitButtonKind.Secondary,
            tag = "identity-review-composer"
        )
    }
}

/** Layout handles of the screen and the pressed bubble; not state, so writing them never recomposes. */
private class BubbleAnchors {
    var root: LayoutCoordinates? = null
    var pressed: Rect? = null

    fun capture(bubble: LayoutCoordinates?) {
        val screen = root
        pressed = if (bubble != null && screen != null && bubble.isAttached && screen.isAttached) {
            screen.localBoundingBoxOf(bubble)
        } else {
            null
        }
    }
}

/** Resolves the avatar kind for [ChatHeader]: groups and unnamed threads are circles, AI agents are squircles. */
@VisibleForTesting
fun chatHeaderAvatarKind(isGroup: Boolean, isAi: Boolean, hasInitial: Boolean): KitAvatarKind = when {
    isGroup -> KitAvatarKind.Channel
    isAi -> KitAvatarKind.Agent
    !hasInitial -> KitAvatarKind.Channel
    else -> KitAvatarKind.Person
}

/** Shows reaction counts whenever at least one reactor is present, matching Desktop and iOS. */
@VisibleForTesting
fun shouldShowReactionCount(count: Int): Boolean = count >= 1

@Composable
private fun ChatHeader(
    state: ChatState,
    rooted: Boolean,
    onAction: (ChatAction) -> Unit,
    showCall: Boolean,
    showVideoCall: Boolean,
    showDetails: Boolean,
    onMenu: () -> Unit
) {
    if (state.isNotepad) {
        KitChatHeader(
            stringResource(R.string.notepad_title),
            stringResource(R.string.notepad_subtitle),
            { KitNotepadAvatar(AVATAR, tag = "chat-header-notepad-avatar") },
            if (rooted) null else ({ onAction(ChatAction.Back) }),
            onCall = null,
            onVideoCall = null,
            onMore = onMenu,
            onTitleClick = if (showDetails) ({ onAction(ChatAction.Details) }) else null,
            callLabel = stringResource(R.string.chat_call),
            videoCallLabel = stringResource(R.string.chat_video_call),
            moreLabel = stringResource(R.string.chat_conversation_menu),
            tag = "chat-header",
            ai = false
        )
        return
    }
    val peerTitle = state.title?.render()?.let { Bidi.sanitize(it, UntrustedKind.Name) }?.takeIf { it.isNotBlank() }
    val title = peerTitle ?: stringResource(R.string.ui_conversation)
    val locale = LocalConfiguration.current.locales[0]
    val initial = peerTitle?.let { String(Character.toChars(it.codePointAt(0))).uppercase(locale) }
    val group = state.groupId != null
    val avatarKind = chatHeaderAvatarKind(isGroup = group, isAi = state.titleAi, hasInitial = initial != null)
    val audioCallable = !group && (!state.titleAi || state.agentVoiceCallCapable) && (state.loaded || !state.loading)
    val videoCallable = !group && !state.titleAi && (state.loaded || !state.loading)
    KitChatHeader(
        title,
        null,
        {
            KitAvatar(
                label = if (avatarKind == KitAvatarKind.Agent) "" else initial.orEmpty(),
                size = AVATAR,
                kind = avatarKind,
                tag = "chat-header-avatar",
                imagePath = state.peerAvatarPath,
                imageCacheKey = if (group) state.peerAvatarCacheKey else null
            )
        },
        if (rooted) {
            null
        } else {
            { onAction(ChatAction.Back) }
        },
        onCall = if (showCall && audioCallable) ({ onAction(ChatAction.Call) }) else null,
        onVideoCall = if (showVideoCall && videoCallable) ({ onAction(ChatAction.VideoCall) }) else null,
        onMore = onMenu,
        onTitleClick = if (showDetails) ({ onAction(ChatAction.Details) }) else null,
        callLabel = stringResource(R.string.chat_call),
        videoCallLabel = stringResource(R.string.chat_video_call),
        moreLabel = stringResource(R.string.chat_conversation_menu),
        tag = "chat-header",
        ai = state.titleAi && !group
    )
}

@Composable
private fun EmptyTimeline(state: ChatState, onAction: (ChatAction) -> Unit, modifier: Modifier) {
    val problem = state.problem
    val unavailable = state.unavailable
    val noHistory = state.mls?.historyUnavailable
    when {
        // Out of the group with nothing in memory: one centred line says why, never a blank body.
        noHistory != null -> KitMeta(
            noHistory.render(),
            modifier.fillMaxWidth().padding(LocalRFTheme.current.gap.dp),
            centered = true,
            tag = "mls-history-unavailable"
        )
        problem != null -> {
            val syncBusy = problem == uiText(org.ramflux.core.designsystem.R.string.failure_sync_busy)
            KitEmpty(
                if (syncBusy) "refresh-cw" else "circle-alert",
                stringResource(
                    if (syncBusy) org.ramflux.core.designsystem.R.string.failure_sync_busy_title else R.string.ui_unable_to_continue
                ),
                problem.render(),
                modifier,
                action = stringResource(R.string.ui_try_again),
                onAction = { onAction(ChatAction.Refresh) }
            )
        }
        state.loading -> KitEmpty(
            "loader-circle",
            stringResource(R.string.ui_loading_messages),
            stringResource(R.string.ui_reading_private_data),
            modifier
        )
        state.loaded && state.isNotepad -> KitEmpty(
            "bookmark",
            stringResource(R.string.notepad_empty_title),
            stringResource(R.string.notepad_empty_body),
            modifier,
            tag = "notepad-empty"
        )
        state.loaded -> KitEmpty(
            "message-square",
            stringResource(R.string.ui_no_messages),
            stringResource(R.string.ui_this_conversation_has_no_messages),
            modifier
        )
        unavailable != null -> KitEmpty("circle-alert", stringResource(R.string.ui_unable_to_continue), unavailable.render(), modifier)
        else -> Unit
    }
}

/** Timeline entries in reading order; the list draws them bottom-up so the newest message is in view. */
@Immutable
internal sealed interface Entry {
    val key: String

    data class Day(val date: LocalDate, val occurrence: Int = 0) : Entry {
        override val key = if (occurrence == 0) "day:$date" else "day:$date:$occurrence"
    }

    data object Unread : Entry {
        override val key = "unread"
    }

    data class Row(val item: TimelineItem) : Entry {
        override val key = "message:" + item.id
    }

    data object Typing : Entry {
        override val key = "typing"
    }

    data object Older : Entry {
        override val key = "older"
    }
}

/** An entry with the space above it, as a fraction of the layout gap: messages sit apart, chips and dividers close. */
@Immutable
internal data class Placed(val entry: Entry, val space: Float)

internal fun placed(entries: List<Entry>): List<Placed> = entries.mapIndexed { index, entry ->
    val previous = entries.getOrNull(index - 1)
    Placed(entry, entrySpace(previous, entry))
}

/**
 * System events and call records are a quiet run: 4 dp apart inside the run and 8 dp from the messages around it, so a burst
 * of no-op group changes never dominates the timeline (X3). Messages keep their own rhythm; chips and dividers sit close.
 */
internal fun entrySpace(previous: Entry?, entry: Entry): Float {
    if (entry !is Entry.Row || previous !is Entry.Row) return CHIP_SPACE
    val quiet = isQuietRow(entry.item)
    val previousQuiet = isQuietRow(previous.item)
    return when {
        quiet && previousQuiet -> EVENT_RUN_SPACE
        quiet || previousQuiet -> EVENT_EDGE_SPACE
        else -> MESSAGE_SPACE
    }
}

private fun isQuietRow(item: TimelineItem): Boolean = item is CallItem || (item is MessageItem && item.service && !item.deleted)

internal fun isRedundantPrxApprovalWrapperTask(record: org.ramflux.data.TaskRecord): Boolean {
    if (!record.id.startsWith(PRX_WRAPPER_TASK_PREFIX)) return false
    return record.state.trim().lowercase(java.util.Locale.ROOT) in PRX_WRAPPER_PENDING_STATES
}

private const val PRX_WRAPPER_TASK_PREFIX = "prx-"
private val PRX_WRAPPER_PENDING_STATES = setOf("proposed", "needs_me")

private fun entries(state: ChatState, zone: ZoneId): List<Entry> {
    val result = ArrayList<Entry>(state.rows.size + 8)
    val hasInlineApprovals = state.agentApprovals.isNotEmpty()
    if (state.loadingOlder) result += Entry.Older
    var day: LocalDate? = null
    val seenDays = HashMap<LocalDate, Int>()
    state.rows.forEach { row ->
        if (hasInlineApprovals && row is TaskItem && isRedundantPrxApprovalWrapperTask(row.task)) {
            return@forEach
        }
        val date = row.sentAt?.takeIf { it > 0L }?.let { Instant.ofEpochSecond(it).atZone(zone).toLocalDate() }
        if (date != null && date != day) {
            val occurrence = seenDays[date] ?: 0
            seenDays[date] = occurrence + 1
            result += Entry.Day(date, occurrence)
            day = date
        }
        if (row.id == state.firstUnreadId) result += Entry.Unread
        result += Entry.Row(row)
    }
    if (state.peerTyping && !hasInlineApprovals) result += Entry.Typing
    return result
}

@Composable
private fun Timeline(
    state: ChatState,
    stamps: Stamps,
    anchors: BubbleAnchors,
    focusSnapToken: Int,
    onAction: (ChatAction) -> Unit,
    onOpenReactionDetails: (List<ReactionCount>) -> Unit
) {
    val list = remember(state.rows, state.firstUnreadId, state.peerTyping, state.agentApprovals, state.loadingOlder, stamps.zone) {
        placed(entries(state, stamps.zone)).asReversed()
    }
    val actionsLabel = stringResource(R.string.chat_message_actions)
    val listState = rememberLazyListState()
    var scrollToBottomToken by remember { mutableIntStateOf(0) }
    // Reversed layout: index 0 is the newest entry at the bottom; the oldest loaded row has the last index.
    val showScrollToBottom by remember {
        derivedStateOf { listState.firstVisibleItemIndex >= SCROLL_TO_BOTTOM_THRESHOLD }
    }
    LaunchedEffect(scrollToBottomToken) {
        if (scrollToBottomToken > 0) listState.animateScrollToItem(0)
    }
    // If the reader is on the newest row with a partial offset and focuses the composer, uncover the full newest row.
    LaunchedEffect(focusSnapToken) {
        if (focusSnapToken > 0 && listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset > 0) {
            listState.animateScrollToItem(0)
        }
    }
    val nearOldest by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - OLDER_PREFETCH
        }
    }
    val newestKey = list.firstOrNull()?.entry?.key
    val preUpdateIndex = remember(newestKey) { Snapshot.withoutReadObservation { listState.firstVisibleItemIndex } }
    var lastNewestKey by remember { mutableStateOf(newestKey) }
    // "Show" on an `undecryptable` banner scrolls to the placeholder row (an MLS group chat only).
    LaunchedEffect(state.mls?.scrollTo) {
        val target = state.mls?.scrollTo ?: return@LaunchedEffect
        val index = list.indexOfFirst { (it.entry as? Entry.Row)?.item?.id == target.rowId }
        if (index >= 0) listState.animateScrollToItem(index)
    }
    LaunchedEffect(nearOldest, state.hasOlder, state.rows.size) {
        if (nearOldest && state.hasOlder && !state.loadingOlder) onAction(ChatAction.LoadOlder)
    }
    // A new row (or gap-filled batch) at the bottom stays in view while the reader is at the bottom; prepends never move it.
    LaunchedEffect(newestKey) {
        val previous = lastNewestKey
        lastNewestKey = newestKey
        if (newestKey == null || previous == newestKey) return@LaunchedEffect
        val shift = previous?.let { key -> list.indexOfFirst { it.entry.key == key } }?.takeIf { it >= 0 } ?: 0
        if (preUpdateIndex <= 1 || listState.firstVisibleItemIndex <= shift + 1) listState.scrollToItem(0)
    }
    LaunchedEffect(list) {
        snapshotFlow { listState.firstVisibleItemIndex }.collect { firstVisible ->
            val shown = (firstVisible until list.size).firstNotNullOfOrNull { index ->
                when (val item = (list[index].entry as? Entry.Row)?.item) {
                    is MessageItem -> item.takeIf {
                        it.delivery == null &&
                            it.groupDelivery?.kind != GroupDeliveryKind.QUEUED &&
                            it.groupDelivery?.kind != GroupDeliveryKind.DELAYED &&
                            !it.id.startsWith(IDENTITY_LINE) &&
                            !it.id.startsWith(MlsGroupChatMapping.LOCAL) &&
                            !it.id.startsWith(MlsGroupChatMapping.PLACEHOLDER) &&
                            it.id != "floor"
                    }
                    is CallItem -> item
                    is CardItem -> item
                    is TaskItem -> item
                    else -> null
                }
            }
            if (shown != null) onAction(ChatAction.Shown(shown.id))
        }
    }
    // The bubble cap follows the whole timeline width, as on the board, not the width inside the gutters.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cap = kitBubbleCap(maxWidth)
        TimelineList(list, listState, state, stamps, cap, actionsLabel, anchors, onAction, onOpenReactionDetails)
        ScrollToBottomButton(
            visible = showScrollToBottom && state.mls?.trimmed != true,
            onClick = { scrollToBottomToken++ },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = LocalRFTheme.current.gap.dp, bottom = LocalRFTheme.current.gap.dp)
        )
    }
}

@Composable
private fun ScrollToBottomButton(visible: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val label = stringResource(R.string.chat_scroll_to_bottom)
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn() + scaleIn(initialScale = 0.85f),
        exit = fadeOut() + scaleOut(targetScale = 0.85f)
    ) {
        Box(
            Modifier
                .size((theme.gap * SCROLL_TO_BOTTOM_HIT_SCALE).dp)
                .semantics {
                    role = Role.Button
                    contentDescription = label
                }
                .clickable(onClick = onClick)
                .testTag("chat-scroll-to-bottom"),
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier
                    .size((theme.gap * SCROLL_TO_BOTTOM_SIZE_SCALE).dp)
                    .shadow((theme.gap * SCROLL_TO_BOTTOM_ELEVATION_SCALE).dp, CircleShape, clip = false)
                    .clip(CircleShape)
                    .background(theme.surface)
                    .border(Dp.Hairline, theme.line, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                KitIcon("chevron-down", SCROLL_TO_BOTTOM_ICON, theme.text)
            }
        }
    }
}

private const val SCROLL_TO_BOTTOM_THRESHOLD = 2
private const val SCROLL_TO_BOTTOM_HIT_SCALE = 3f
private const val SCROLL_TO_BOTTOM_SIZE_SCALE = 2.5f
private const val SCROLL_TO_BOTTOM_ELEVATION_SCALE = 0.125f
private const val SCROLL_TO_BOTTOM_ICON = 20f

@Composable
private fun TimelineList(
    list: List<Placed>,
    listState: LazyListState,
    state: ChatState,
    stamps: Stamps,
    cap: Dp,
    actionsLabel: String,
    anchors: BubbleAnchors,
    onAction: (ChatAction) -> Unit,
    onOpenReactionDetails: (List<ReactionCount>) -> Unit
) {
    val gap = LocalRFTheme.current.gap
    LazyColumn(
        Modifier.fillMaxSize().testTag("chat-timeline"),
        state = listState,
        contentPadding = PaddingValues(bottom = (gap * .5f).dp),
        reverseLayout = true,
        verticalArrangement = Arrangement.Bottom
    ) {
        items(list, key = { it.entry.key }, contentType = { it.entry::class }) { placed ->
            val entry = placed.entry
            val padded = Modifier.fillMaxWidth().padding(start = gap.dp, end = gap.dp, top = (gap * placed.space).dp)
            when (entry) {
                is Entry.Day -> KitDateChip(
                    stamps.day(entry.date, stringResource(R.string.chat_date_today), stringResource(R.string.chat_date_yesterday)),
                    Modifier.padding(top = (gap * placed.space).dp)
                )
                Entry.Unread -> KitUnreadDivider(stringResource(R.string.chat_unread_divider), padded)
                Entry.Typing -> KitMeta(stringResource(R.string.ui_peer_typing), padded)
                Entry.Older -> KitMeta(stringResource(R.string.chat_loading_older), padded, centered = true)
                is Entry.Row -> when (val row = entry.item) {
                    is CallItem -> Box(padded, contentAlignment = Alignment.Center) {
                        CallRecordChip(stringResource(R.string.ui_call_record_unavailable), stamps.time(row.sentAt), row.id)
                    }
                    // Group service rows (member added, name changed, ...) are centred lines, never a bubble.
                    is MessageItem -> if (row.service && !row.deleted) {
                        if (state.mls != null) {
                            MlsServiceRow(row, state.mls.voidableRowId == row.id, padded, onAction)
                        } else {
                            Column(padded.testTag("service-" + row.id), horizontalAlignment = Alignment.CenterHorizontally) {
                                KitMeta(row.line?.let { groupLineText(it) } ?: row.content.render(), centered = true)
                            }
                        }
                    } else {
                        Message(row, state, stamps, cap, padded, actionsLabel, anchors, onAction, onOpenReactionDetails)
                    }
                    is CardItem -> DirectCardMessage(row, state, cap, padded, actionsLabel, anchors, onAction, onOpenReactionDetails)
                    is TaskItem -> ChatTaskCard(row, cap, padded, onAction)
                }
            }
        }
    }
}

/** A call in the timeline: one compact capsule with a phone glyph, the record line and its time (rule 2.4-7). */
@Composable
private fun CallRecordChip(label: String, time: String?, id: String) {
    val theme = LocalRFTheme.current
    val shape = RoundedCornerShape(theme.radius_chip.dp)
    Row(
        Modifier
            .background(theme.surface, shape)
            .padding(horizontal = (theme.gap * HALF).dp, vertical = (theme.gap * CALL_CHIP_PAD_V_SCALE).dp)
            .testTag("call-record-" + id),
        horizontalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        KitIcon("phone", CALL_CHIP_ICON, theme.secondary)
        KitText(
            label,
            Modifier.weight(1f, fill = false),
            style = kitStyle(theme.size_meta, androidx.compose.ui.text.font.FontWeight.Normal, theme.secondary, CALL_CHIP_LINE),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
        )
        if (!time.isNullOrEmpty()) {
            // The separator is drawn, not text, so no locale has to translate punctuation.
            Box(Modifier.size(CALL_CHIP_DOT.dp).clip(CircleShape).background(theme.secondary))
            KitText(
                time,
                style = kitStyle(theme.size_meta, androidx.compose.ui.text.font.FontWeight.Normal, theme.secondary, CALL_CHIP_LINE),
                maxLines = 1
            )
        }
    }
}

private const val CALL_CHIP_ICON = 14f
private const val CALL_CHIP_PAD_V_SCALE = 0.25f
private const val CALL_CHIP_LINE = 1.3f
private const val CALL_CHIP_DOT = 2.5f

@Composable
private fun Message(
    row: MessageItem,
    state: ChatState,
    stamps: Stamps,
    cap: Dp,
    modifier: Modifier,
    actionsLabel: String,
    anchors: BubbleAnchors,
    onAction: (ChatAction) -> Unit,
    onOpenReactionDetails: (List<ReactionCount>) -> Unit = {}
) {
    val own = row.own
    val open = actionsFor(row, state.mls != null, state.isNotepad).isNotEmpty()
    val provenance = row.sourceLabel?.takeIf { it.isNotBlank() && !row.deleted }?.let {
        stringResource(R.string.notepad_saved_from, Bidi.sanitize(it, UntrustedKind.Name))
    }
    val bubble = remember(row.id) { arrayOfNulls<LayoutCoordinates>(1) }
    val select = {
        anchors.capture(bubble[0])
        onAction(ChatAction.Select(row.id))
    }
    Box(modifier, contentAlignment = if (own) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(horizontalAlignment = if (own) Alignment.End else Alignment.Start) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val failedOutbox = row.delivery == LocalDelivery.FAILED && row.local != LocalRow.CANCELLED
                val failedGroup = row.groupDelivery?.kind == GroupDeliveryKind.NOT_SENT
                if (failedOutbox || failedGroup) {
                    val canTapRetry = when {
                        failedGroup -> state.mls?.limitedUntil == null
                        else ->
                            row.local == LocalRow.UNDECIDED ||
                                ((row.local == LocalRow.LOCAL || row.local == LocalRow.SENT_MAYBE) && row.canRetry)
                    }
                    val markAction: (() -> Unit)? = if (canTapRetry) ({ onAction(ChatAction.Retry(row.id)) }) else null
                    val markDescription = if (canTapRetry) stringResource(R.string.chat_tap_to_retry) else null
                    KitFailedMark(
                        description = markDescription,
                        tag = if (failedGroup) "mls-retry-icon" else "chat-retry-icon",
                        onClick = markAction
                    )
                    if (markAction == null) Spacer(Modifier.width((LocalRFTheme.current.gap * .5f).dp))
                }
                val press = Modifier.onGloballyPositioned { bubble[0] = it }.then(
                    if (open) {
                        Modifier
                            .pointerInput(row.id) { detectTapGestures(onLongPress = { select() }) }
                            .semantics {
                                onLongClick(actionsLabel) {
                                    select()
                                    true
                                }
                            }
                    } else {
                        Modifier
                    }
                )
                Column(
                    horizontalAlignment = if (own) Alignment.End else Alignment.Start,
                    verticalArrangement = Arrangement.spacedBy((LocalRFTheme.current.gap * .25f).dp)
                ) {
                    if (isStickerMessage(row)) {
                        StickerMessage(
                            row = row,
                            own = own,
                            group = state.groupId != null,
                            time = stamps.time(row.sentAt),
                            modifier = Modifier.onGloballyPositioned { bubble[0] = it },
                            longClickLabel = if (open) actionsLabel else null,
                            onLongClick = if (open) select else null,
                            onAction = onAction
                        )
                    } else if (row.card != null) {
                        GroupCardMessage(
                            row = row,
                            card = row.card,
                            own = own,
                            group = state.groupId != null,
                            stamps = stamps,
                            cap = cap,
                            modifier = press,
                            onAction = onAction
                        )
                    } else {
                        val text = (row.content as? UiText.Data)?.value
                        val hasCaptionBubble = row.attachments.isEmpty() || !text.isNullOrBlank()
                        Attachments(
                            items = row.attachments,
                            own = own,
                            time = stamps.time(row.sentAt),
                            cap = cap,
                            onAction = onAction,
                            row = row,
                            group = state.groupId != null,
                            showFooterMeta = !hasCaptionBubble,
                            provenance = if (!hasCaptionBubble) provenance else null,
                            longClickLabel = if (open) actionsLabel else null,
                            onLongClick = if (open) select else null
                        )
                        if (hasCaptionBubble) {
                            Bubble(row, own, state.groupId != null, stamps, cap, press, onAction, provenance)
                        } else if (row.attachments.none { it.voiceNote }) {
                            Box(press)
                        }
                    }
                }
            }
            if (row.reactions.isNotEmpty()) {
                val canReact = !row.deleted &&
                    !row.placeholder &&
                    !row.service &&
                    row.delivery == null &&
                    row.groupDelivery == null &&
                    row.line == null &&
                    !row.id.startsWith(IDENTITY_LINE) &&
                    state.mls?.readOnly == null
                Reactions(row.id, row.reactions, canReact, onAction) {
                    onOpenReactionDetails(row.reactions)
                }
            }
            if (row.groupDelivery != null) {
                GroupStateLine(row, state.mls?.limitedUntil != null, onAction)
            } else if (row.delivery == LocalDelivery.FAILED) {
                FailedLine(row, onAction)
            }
        }
    }
}

/** Renders a group card post through `:feature:cards` while keeping reply context, author/AI metadata, and timestamp. */
@Composable
private fun GroupCardMessage(
    row: MessageItem,
    card: CardItem,
    own: Boolean,
    group: Boolean,
    stamps: Stamps,
    cap: Dp,
    modifier: Modifier = Modifier,
    onAction: (ChatAction) -> Unit = {}
) {
    val theme = LocalRFTheme.current
    val author = if (group && !own) row.sender.ifBlank { stringResource(R.string.chat_member_fallback) } else null
    val showAi = if (group) row.senderAi else true
    val quote = row.replyPreview?.render()?.takeIf { it.isNotBlank() }
    val time = stamps.time(row.sentAt)
    Column(
        modifier.widthIn(max = cap).testTag(row.id),
        horizontalAlignment = if (own) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp)
    ) {
        if (quote != null) {
            Row(
                Modifier
                    .widthIn(max = cap)
                    .clip(RoundedCornerShape(theme.radius_sm.dp))
                    .background(theme.surface)
                    .padding(horizontal = (theme.gap * HALF).dp, vertical = (theme.gap * QUARTER).dp),
                horizontalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitIcon("reply", CARD_QUOTE_ICON, theme.secondary)
                KitMeta(quote, tone = theme.secondary)
            }
        }
        CardView(card, cap, Modifier.fillMaxWidth(), onAction, author = author, showAiMarker = showAi)
        if (!time.isNullOrBlank()) {
            KitMeta(time, Modifier.align(Alignment.End), tone = theme.secondary)
        }
    }
}

/** The state line under an MLS group row; a refused or failed send offers Retry, an explicit tap that sends under a new local id. */
@Composable
private fun GroupStateLine(row: MessageItem, locked: Boolean, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val delivery = row.groupDelivery ?: return
    val failed = delivery.kind == GroupDeliveryKind.NOT_SENT
    if (failed && !locked && delivery.reason == GroupReason.GENERIC) {
        KitTextAction(
            stringResource(R.string.chat_tap_to_retry),
            { onAction(ChatAction.Retry(row.id)) },
            Modifier.padding(top = (theme.gap * .25f).dp),
            tone = KitActionTone.Danger,
            tag = "mls-retry"
        )
        return
    }
    Row(
        Modifier.padding(top = (theme.gap * .25f).dp),
        horizontalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        KitMeta(groupDeliveryText(delivery), tone = if (failed) theme.danger else null, tag = "mls-send-state")
        if (failed) {
            if (locked) {
                KitMeta(
                    stringResource(R.string.group_send_retry),
                    Modifier.testTag("mls-retry"),
                    tone = null
                )
            } else {
                KitTextAction(
                    stringResource(R.string.group_send_retry),
                    { onAction(ChatAction.Retry(row.id)) },
                    tone = KitActionTone.Danger,
                    tag = "mls-retry"
                )
            }
        }
    }
}

@Composable
private fun DirectCardMessage(
    card: CardItem,
    state: ChatState,
    cap: Dp,
    modifier: Modifier,
    actionsLabel: String,
    anchors: BubbleAnchors,
    onAction: (ChatAction) -> Unit,
    onOpenReactionDetails: (List<ReactionCount>) -> Unit = {}
) {
    val canAct = state.mls == null && !card.messageId.isNullOrBlank()
    val bubble = remember(card.id) { arrayOfNulls<LayoutCoordinates>(1) }
    val select = {
        anchors.capture(bubble[0])
        onAction(ChatAction.Select(card.id))
    }
    val press = Modifier.onGloballyPositioned { bubble[0] = it }.then(
        if (canAct) {
            Modifier
                .pointerInput(card.id) { detectTapGestures(onLongPress = { select() }) }
                .semantics {
                    onLongClick(actionsLabel) {
                        select()
                        true
                    }
                }
        } else {
            Modifier
        }
    )
    Box(modifier, contentAlignment = if (card.own) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(horizontalAlignment = if (card.own) Alignment.End else Alignment.Start) {
            CardView(card, cap, press.widthIn(max = cap).testTag(card.id), onAction)
            if (card.reactions.isNotEmpty()) {
                Reactions(card.id, card.reactions, canAct, onAction) {
                    onOpenReactionDetails(card.reactions)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun Reactions(
    rowId: String,
    reactions: List<ReactionCount>,
    canReact: Boolean,
    onAction: (ChatAction) -> Unit,
    onOpenDetails: () -> Unit = {}
) {
    val theme = LocalRFTheme.current
    val ack = stringResource(R.string.ui_reaction_ack)
    val likeLabel = stringResource(R.string.chat_like)
    val detailsLabel = stringResource(R.string.chat_reactions_sheet_title)
    FlowRow(
        Modifier
            .padding(top = (theme.gap * QUARTER).dp)
            .testTag("message-reaction-counts"),
        horizontalArrangement = Arrangement.spacedBy((theme.gap * REACTION_PILL_GAP_SCALE).dp),
        verticalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp)
    ) {
        reactions.forEach { reaction ->
            val token = if (reaction.token == ChatReaction.ACK) {
                ack
            } else {
                Bidi.sanitize(reaction.token, UntrustedKind.Excerpt)
            }
            val label = if (shouldShowReactionCount(reaction.count)) {
                stringResource(R.string.chat_reaction_count, token, reaction.count)
            } else {
                token
            }
            val clickLabel = if (reaction.token == LIKE_EMOJI && !reaction.mine) {
                likeLabel
            } else {
                stringResource(R.string.chat_react_with, token)
            }
            // Rule 2.4-2: a capsule; mine is the selected tint with a strong hairline, never an ink outline.
            val shape = RoundedCornerShape(theme.radius_chip.dp)
            val fill = if (reaction.mine) theme.selected else theme.surface_white
            val strokeWidth = REACTION_PILL_STROKE.dp
            val strokeColor = if (reaction.mine) theme.line_strong else theme.line
            val textColor = if (reaction.mine) theme.text else theme.secondary
            val weight = if (reaction.mine) {
                androidx.compose.ui.text.font.FontWeight.SemiBold
            } else {
                androidx.compose.ui.text.font.FontWeight.Medium
            }
            Row(
                Modifier
                    .heightIn(min = REACTION_PILL_MIN_HEIGHT.dp)
                    .widthIn(min = REACTION_PILL_MIN_WIDTH.dp)
                    .clip(shape)
                    .background(fill, shape)
                    .border(strokeWidth, strokeColor, shape)
                    .then(
                        if (canReact) {
                            Modifier
                                .semantics {
                                    role = Role.Checkbox
                                    selected = reaction.mine
                                    onLongClick(detailsLabel) {
                                        onOpenDetails()
                                        true
                                    }
                                }
                                .combinedClickable(
                                    onClickLabel = clickLabel,
                                    onClick = { onAction(ChatAction.React(reaction.token, rowId)) },
                                    onLongClickLabel = detailsLabel,
                                    onLongClick = onOpenDetails
                                )
                        } else {
                            Modifier
                                .semantics {
                                    selected = reaction.mine
                                    onLongClick(detailsLabel) {
                                        onOpenDetails()
                                        true
                                    }
                                }
                        }
                    )
                    .padding(
                        horizontal = (theme.gap * REACTION_PILL_H_PAD_SCALE).dp,
                        vertical = (theme.gap * REACTION_PILL_V_PAD_SCALE).dp
                    )
                    .testTag("reaction-pill-" + rowId + "-" + reaction.token),
                horizontalArrangement = Arrangement.spacedBy(
                    (theme.gap * REACTION_PILL_INNER_GAP_SCALE).dp,
                    Alignment.CenterHorizontally
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitText(
                    label,
                    style = kitStyle(theme.size_meta, weight, textColor, REACTION_PILL_TEXT_LINE)
                        .copy(fontFeatureSettings = "tnum")
                )
            }
        }
    }
}

/**
 * The line under a local row that did not go: what happened, then its actions as real buttons (never joined to the
 * sentence). A cancelled send is neutral ("Send again", "Delete"); an undecided delete for everyone adds its second line
 * and "Remove from this phone"; a stopped send offers "Delete for everyone" and "Remove from this phone"; a send that
 * did not go offers Retry. The buttons flow to the next line when they do not fit beside each other, aligned to the end.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FailedLine(row: MessageItem, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val cancelled = row.local == LocalRow.CANCELLED
    val simpleRetry = !cancelled && row.failure == null && row.failureDetail == null &&
        (row.local == LocalRow.LOCAL || row.local == LocalRow.SENT_MAYBE) && row.canRetry
    if (simpleRetry) {
        KitTextAction(
            stringResource(R.string.chat_tap_to_retry),
            { onAction(ChatAction.Retry(row.id)) },
            Modifier.padding(top = (theme.gap * .25f).dp),
            tone = KitActionTone.Danger,
            tag = "chat-retry"
        )
        return
    }
    val first = row.failure?.render() ?: stringResource(R.string.chat_not_sent)
    val detail = row.failureDetail?.render()
    val actions = failedActions(row)
    // Read as one element: "Not deleted for everyone. It may have reached the chat." A cancelled row already says
    // "Cancelled" on the item, so only its actions follow.
    val status: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.End) {
            KitMeta(first, tone = theme.danger)
            if (detail != null) KitMeta(detail, tone = theme.danger)
        }
    }
    Column(Modifier.padding(top = (theme.gap * .25f).dp), horizontalAlignment = Alignment.End) {
        // A two-line status keeps its own line; a one-line "Not sent" shares the line with Retry when both fit.
        if (!cancelled && detail != null) status(Modifier)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy((theme.gap * .25f).dp, Alignment.End),
            verticalArrangement = Arrangement.Center
        ) {
            if (!cancelled && detail == null) status(Modifier.align(Alignment.CenterVertically))
            actions.forEach { action ->
                KitTextAction(
                    stringResource(action.label),
                    { onAction(action.action(row.id)) },
                    Modifier.align(Alignment.CenterVertically),
                    tone = action.tone,
                    tag = action.tag
                )
            }
        }
    }
}

private class FailedAction(val label: Int, val tone: KitActionTone, val tag: String, val action: (String) -> ChatAction)

/** The actions of a local row that did not go, in visual order (start to end) as the contract sets it. */
private fun failedActions(row: MessageItem): List<FailedAction> = buildList {
    val retry = FailedAction(R.string.chat_retry, KitActionTone.Accent, "chat-retry") { ChatAction.Retry(it) }
    val remove = FailedAction(R.string.chat_remove_from_phone, KitActionTone.Danger, "chat-remove") { ChatAction.RemoveFromPhone(it) }
    when (row.local) {
        // A stopped send is never sent again: it is deleted for everyone or removed from this phone.
        LocalRow.STOPPED -> {
            add(FailedAction(R.string.ui_delete_for_everyone, KitActionTone.Danger, "chat-delete-everyone") { ChatAction.DeleteSend(it) })
            add(remove)
        }
        LocalRow.UNDECIDED -> {
            add(retry)
            add(remove)
        }
        LocalRow.CANCELLED -> {
            if (row.canRetry) add(FailedAction(R.string.chat_send_again, KitActionTone.Accent, "chat-retry") { ChatAction.Retry(it) })
            add(FailedAction(R.string.chat_delete, KitActionTone.Quiet, "chat-delete") { ChatAction.Discard(it) })
        }
        LocalRow.LOCAL, LocalRow.SENT_MAYBE -> if (row.canRetry) add(retry)
        LocalRow.DELETING -> Unit
    }
}

@Composable
private fun Bubble(
    row: MessageItem,
    own: Boolean,
    group: Boolean,
    stamps: Stamps,
    cap: Dp?,
    modifier: Modifier = Modifier,
    onAction: (ChatAction) -> Unit = {},
    provenance: String? = null
) {
    val paused = row.attachments.isNotEmpty() && row.attachments.all { it.status == AttachmentStatus.PAUSED }
    val status = when {
        // A paused media send says the same in its footer as in its status row.
        paused -> stringResource(R.string.chat_media_paused)
        else -> when (row.delivery) {
            LocalDelivery.QUEUED -> stringResource(R.string.chat_queued)
            LocalDelivery.SENDING -> stringResource(R.string.chat_sending)
            LocalDelivery.FAILED, null -> stamps.time(row.sentAt)
        }
    }
    val joinLink = if (!group && !row.deleted) {
        org.ramflux.data.MlsGroupDeepLink.extract((row.content as? UiText.Data)?.value)
    } else {
        null
    }
    if (joinLink != null) {
        val theme = LocalRFTheme.current
        Column(
            modifier
                .then(if (cap != null) Modifier.widthIn(max = cap) else Modifier)
                .clip(RoundedCornerShape(theme.radius_card.dp))
                .background(theme.overlay)
                .padding(theme.gap.dp)
                .testTag("dm-group-invite-card"),
            verticalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp)
        ) {
            KitMeta(stringResource(R.string.chat_group_invite_title), tag = "dm-group-invite-title")
            KitButton(
                stringResource(R.string.chat_group_invite_join),
                { onAction(ChatAction.JoinGroupFromLink(joinLink)) },
                Modifier.fillMaxWidth(),
                tag = "dm-group-invite-join"
            )
            if (!status.isNullOrBlank()) KitMeta(status)
        }
        return
    }
    KitBubble(
        row.content.render(),
        modifier,
        kind = if (own) KitBubbleKind.Own else KitBubbleKind.Incoming,
        time = status,
        edited = if (row.edited && !row.deleted) stringResource(R.string.ui_edited) else null,
        sender = if (group && !own) row.sender.ifBlank { stringResource(R.string.chat_member_fallback) } else null,
        agentTag = if (group && !own && row.senderAi) stringResource(org.ramflux.core.designsystem.R.string.kit_ai_marker) else null,
        pending = row.delivery == LocalDelivery.QUEUED || row.delivery == LocalDelivery.SENDING ||
            (row.groupDelivery != null && row.groupDelivery.kind != GroupDeliveryKind.NOT_SENT),
        read = row.receipt == Receipt.READ,
        sentOnly = row.receipt == Receipt.SENT,
        quote = row.replyPreview?.render(),
        provenance = provenance,
        // A deleted message is a tombstone: quiet outline, italic text, the time stays, no ticks or edit mark.
        tombstone = row.deleted,
        ticks = row.receipt != null && row.delivery == null && !row.deleted,
        receiptLabel = row.receipt?.let { stringResource(receiptLabel(it)) },
        maxWidth = cap,
        tag = row.id
    )
}

private fun receiptLabel(receipt: Receipt) = when (receipt) {
    Receipt.SENT -> R.string.ui_receipt_sent
    Receipt.DELIVERED -> R.string.ui_receipt_delivered
    Receipt.READ -> R.string.ui_receipt_read
}

@Composable
private fun Notices(state: ChatState, onAction: (ChatAction) -> Unit) {
    val gap = LocalRFTheme.current.gap
    val failures =
        listOfNotNull(
            state.problem.takeIf {
                state.rows.isNotEmpty()
            },
            state.unavailable.takeIf { state.loaded || state.rows.isNotEmpty() }
        )
    val notes = listOfNotNull(state.deliveryNotice)
    val erase = state.erase
    val showStopAgent = state.titleAi && state.peerTyping && state.agentApprovals.isEmpty()
    if (failures.isEmpty() && notes.isEmpty() && erase == null && !showStopAgent) return
    Column(
        Modifier.fillMaxWidth().padding(horizontal = gap.dp, vertical = (gap * .5f).dp),
        verticalArrangement = Arrangement.spacedBy((gap * .5f).dp)
    ) {
        val syncBusy = uiText(org.ramflux.core.designsystem.R.string.failure_sync_busy)
        failures.forEach { KitTipBar(it.render(), if (it == syncBusy) "refresh-cw" else "circle-alert") }
        notes.forEach { KitTipBar(it.render(), "info") }
        if (showStopAgent) {
            KitTipBar(
                stringResource(if (state.stoppingAgentTurn) R.string.chat_stopping_agent else R.string.chat_agent_replying),
                "loader-circle",
                action = if (state.stoppingAgentTurn) null else stringResource(R.string.chat_stop_agent),
                onAction = if (state.stoppingAgentTurn) null else ({ onAction(ChatAction.StopAgentTurn()) }),
                loading = true,
                tag = "chat-stop-agent"
            )
        }
        erase?.let {
            KitTipBar(
                it.text.render(),
                if (it.failed) "circle-alert" else "info",
                action = if (it.retry) stringResource(R.string.chat_retry) else null,
                onAction = if (it.retry) ({ onAction(ChatAction.RetryErase) }) else null,
                tag = "chat-erase"
            )
        }
    }
}

/**
 * Photo picker (no storage permission), the system camera (after the permission flow) or the document
 * picker; presented as a bottom modal sheet matching iOS AttachSheet.
 */
@Composable
private fun AttachMenu(showCamera: Boolean, onAction: (ChatAction) -> Unit, onClose: () -> Unit) {
    val sources = listOfNotNull(PickSource.PHOTO, PickSource.CAMERA.takeIf { showCamera }, PickSource.FILE)
    KitModalSheet(
        onDismissRequest = onClose,
        tag = "attach-menu",
        title = stringResource(R.string.ui_attach)
    ) {
        sources.forEachIndexed { index, source ->
            val (label, icon) = when (source) {
                PickSource.PHOTO -> stringResource(R.string.chat_attach_photo) to "images"
                PickSource.CAMERA -> stringResource(R.string.chat_attach_camera) to "camera"
                PickSource.FILE -> stringResource(R.string.chat_attach_file) to "paperclip"
            }
            KitRow(
                label = label,
                onClick = {
                    onClose()
                    onAction(ChatAction.Pick(source))
                },
                icon = icon,
                trailing = KitRowTrailing.None,
                divider = index < sources.lastIndex,
                testTag = "attach-menu-" + source.name.lowercase()
            )
        }
        KitButton(
            stringResource(R.string.ui_cancel),
            onClose,
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Tonal,
            size = KitButtonSize.Compact,
            tag = "attach-menu-cancel",
            tagTarget = true
        )
    }
}

/** Bottom modal sheet presenting selectable message text inside a [SelectionContainer]. */
@Composable
private fun SelectTextSheet(text: String, onClose: () -> Unit) {
    val theme = LocalRFTheme.current
    KitModalSheet(
        onDismissRequest = onClose,
        tag = "chat-select-text-sheet",
        title = stringResource(R.string.chat_action_select_text)
    ) {
        SelectionContainer {
            KitText(
                Bidi.sanitize(text, UntrustedKind.Excerpt),
                Modifier.fillMaxWidth().testTag("chat-select-text"),
                style = kitStyle(theme.size_mobile_body, androidx.compose.ui.text.font.FontWeight.Normal, theme.text, SELECT_TEXT_LINE)
            )
        }
        KitButton(
            stringResource(R.string.group_chat_mention_close),
            onClose,
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Tonal,
            size = KitButtonSize.Compact,
            tag = "chat-select-text-close",
            tagTarget = true
        )
    }
}

/** The conversation menu: media and files, storage, details, and Clear Notepad inside Notepad. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.ChatMenu(
    showDetails: Boolean,
    showStorage: Boolean,
    group: Boolean,
    isNotepad: Boolean,
    onAction: (ChatAction) -> Unit,
    onClose: () -> Unit
) {
    val theme = LocalRFTheme.current
    BackHandler(onBack = onClose)
    Box(
        Modifier
            .matchParentSize()
            .background(theme.scrim)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose)
            .testTag("chat-menu-scrim")
    )
    val actions = listOfNotNull(
        ChatAction.OpenGallery.takeIf { !group },
        ChatAction.Refresh.takeIf { group },
        ChatAction.Storage.takeIf { showStorage && !group },
        ChatAction.Details.takeIf { showDetails },
        ChatAction.AskClearNotepad.takeIf { isNotepad }
    )
    KitContextMenu(
        actions.map { action ->
            when (action) {
                ChatAction.Storage -> KitMenuEntry(stringResource(R.string.storage_title), "hard-drive")
                ChatAction.Details -> KitMenuEntry(stringResource(R.string.chat_conversation_details), "info")
                ChatAction.Refresh -> KitMenuEntry(stringResource(R.string.group_chat_refresh), "refresh-cw")
                ChatAction.AskClearNotepad -> KitMenuEntry(
                    stringResource(R.string.notepad_clear_action),
                    "trash-2",
                    danger = true,
                    groupBefore = actions.size > 1
                )
                else -> KitMenuEntry(stringResource(R.string.gallery_title), "layout-grid")
            }
        },
        { index ->
            onClose()
            onAction(actions[index])
        },
        Modifier.align(Alignment.TopEnd).padding(top = (HEADER_HEIGHT + theme.gap * QUARTER).dp, end = theme.gap.dp),
        tag = "chat-menu"
    )
}

/**
 * The forward chooser over the timeline: a lazy, keyed list of direct conversations that loads the next
 * directory page near its end. Titles are peer-controlled names.
 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.ForwardChooser(
    sheet: ForwardSheet,
    bottomInset: WindowInsets,
    onAction: (ChatAction) -> Unit
) {
    val theme = LocalRFTheme.current
    BackHandler { onAction(ChatAction.CloseForward) }
    val listState = rememberLazyListState()
    val nearEnd by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - OLDER_PREFETCH
        }
    }
    LaunchedEffect(nearEnd, sheet.hasMore, sheet.rows.size) {
        if (nearEnd && sheet.hasMore && !sheet.loading) onAction(ChatAction.ForwardMore)
    }
    Column(
        Modifier
            .matchParentSize()
            .background(theme.bg)
            .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
            .testTag("forward-chooser")
    ) {
        KitPageHeader(
            stringResource(R.string.chat_forward_title),
            actionLabel = stringResource(R.string.chat_forward_close),
            onAction = { onAction(ChatAction.CloseForward) },
            tag = "forward-header"
        )
        sheet.problem?.let { KitTipBar(it.render(), "circle-alert", Modifier.padding(theme.gap.dp)) }
        if (sheet.sending) KitMeta(stringResource(R.string.chat_forward_sending), Modifier.padding(theme.gap.dp), centered = true)
        when {
            sheet.rows.isEmpty() && sheet.loading -> KitMeta(
                stringResource(R.string.ui_loading_messages),
                Modifier.fillMaxWidth().padding(theme.gap.dp),
                centered = true
            )
            sheet.rows.isEmpty() && sheet.problem == null -> KitEmpty("forward", stringResource(R.string.chat_forward_empty), "")
            else -> LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState) {
                items(sheet.rows, key = { it.conversation }, contentType = { "target" }) { row ->
                    val name = row.title.ifBlank { stringResource(R.string.ui_conversation) }
                    KitRow(
                        name,
                        { onAction(ChatAction.ForwardTo(row.conversation)) },
                        enabled = !sheet.sending,
                        trailing = KitRowTrailing.None,
                        peer = row.title.isNotBlank(),
                        testTag = "forward-" + row.conversation
                    )
                }
            }
        }
    }
}

/** The actions the read model and the SDK support for a message; nothing else is offered. */
private enum class MessageAction {
    REPLY,
    TRANSCRIBE_VOICE,
    HIDE_TRANSCRIPT,
    SHOW_TRANSCRIPT,
    COPY_TRANSCRIPT,
    SAVE_TO_NOTEPAD,
    FORWARD,
    COPY,
    SELECT_TEXT,
    EDIT,
    DELETE_FOR_ME,
    DELETE_FOR_EVERYONE,
    DISCARD,
    DELETE_SEND,
    REMOVE
}

private fun MutableList<MessageAction>.addVoiceTranscriptActions(row: MessageItem) {
    val hasPlayableVoiceNote = row.attachments.any {
        it.voiceNote &&
            it.status != AttachmentStatus.EXPIRED &&
            it.status != AttachmentStatus.REVOKED &&
            it.status != AttachmentStatus.NOT_ON_DEVICE
    }
    if (!hasPlayableVoiceNote) return
    when (row.voiceTranscript) {
        VoiceTranscriptUiState.Idle, VoiceTranscriptUiState.NoSpeech, is VoiceTranscriptUiState.Failed ->
            add(MessageAction.TRANSCRIBE_VOICE)
        is VoiceTranscriptUiState.Ready -> {
            add(if (row.voiceTranscriptCollapsed) MessageAction.SHOW_TRANSCRIPT else MessageAction.HIDE_TRANSCRIPT)
            add(MessageAction.COPY_TRANSCRIPT)
        }
        is VoiceTranscriptUiState.Loading -> Unit
    }
}

private fun actionsFor(row: MessageItem, group: Boolean = false, isNotepad: Boolean = false): List<MessageAction> = buildList {
    if (group) {
        // An MLS group row: copy for any text; Discard only for a send that was not accepted; "Delete for everyone" for an
        // own posted row. A queued or delayed post belongs to the SDK and can be neither dropped nor deleted here.
        val state = row.groupDelivery
        val text = (row.content as? UiText.Data)?.value?.isNotBlank() == true && row.line == null
        if (state != null || row.delivery != null) {
            if (text) {
                add(MessageAction.COPY)
                add(MessageAction.SELECT_TEXT)
            }
            if (state?.kind == GroupDeliveryKind.NOT_SENT) add(MessageAction.DISCARD)
            return@buildList
        }
        if (row.line != null || row.deleted) return@buildList
        add(MessageAction.REPLY)
        addVoiceTranscriptActions(row)
        if (!isNotepad) add(MessageAction.SAVE_TO_NOTEPAD)
        if (text) {
            add(MessageAction.COPY)
            add(MessageAction.SELECT_TEXT)
        }
        if (row.deletable) add(MessageAction.DELETE_FOR_EVERYONE)
        return@buildList
    }
    if (row.delivery != null) {
        // A local message the SDK has not accepted: it can be copied, and dropped only while its request never left; a
        // media send that may have left is deleted for everyone, and an undecided delete is removed from this phone.
        if ((row.content as? UiText.Data)?.value?.isNotBlank() == true) {
            add(MessageAction.COPY)
            add(MessageAction.SELECT_TEXT)
        }
        when (row.local) {
            LocalRow.LOCAL, LocalRow.CANCELLED -> if (row.delivery != LocalDelivery.SENDING) add(MessageAction.DISCARD)
            LocalRow.SENT_MAYBE -> add(MessageAction.DELETE_SEND)
            LocalRow.UNDECIDED -> add(MessageAction.REMOVE)
            LocalRow.STOPPED -> {
                add(MessageAction.DELETE_SEND)
                add(MessageAction.REMOVE)
            }
            LocalRow.DELETING -> Unit
        }
        return@buildList
    }
    if (!row.deleted && !row.placeholder) {
        add(MessageAction.REPLY)
        if (!row.service) addVoiceTranscriptActions(row)
        if (!isNotepad) add(MessageAction.SAVE_TO_NOTEPAD)
    }
    if (forwardable(row)) add(MessageAction.FORWARD)
    if (!row.deleted && !row.placeholder && (row.content as? UiText.Data)?.value?.isNotBlank() == true) {
        add(MessageAction.COPY)
        add(MessageAction.SELECT_TEXT)
    }
    if (row.own && !row.deleted && !row.placeholder && !row.service && (row.content as? UiText.Data)?.value?.isNotBlank() == true) {
        add(MessageAction.EDIT)
    }
    if (!row.deleted && !row.service && !row.id.startsWith(IDENTITY_LINE)) {
        if (!isNotepad) add(MessageAction.DELETE_FOR_ME)
        if (!row.placeholder) {
            add(MessageAction.DELETE_FOR_EVERYONE)
        }
    }
}

private val LIKE_EMOJI = CHAT_QUICK_REACTIONS.first()

/** Canonical 7 quick reactions (`WA-TG-REACTION-BAR-SPEC-01`); `+` opens the full searchable emoji picker. */
internal val QUICK_REACTIONS = CHAT_QUICK_REACTIONS

private fun cardActionsFor(card: CardItem, isNotepad: Boolean = false): List<MessageAction> = if (card.messageId.isNullOrBlank()) {
    emptyList()
} else {
    buildList {
        add(MessageAction.REPLY)
        if (!isNotepad) add(MessageAction.SAVE_TO_NOTEPAD)
        if (!isNotepad) add(MessageAction.DELETE_FOR_ME)
        add(MessageAction.DELETE_FOR_EVERYONE)
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.CardMessageActions(
    card: CardItem,
    isNotepad: Boolean,
    anchor: Rect?,
    cap: Dp,
    bottomInset: WindowInsets,
    onAction: (ChatAction) -> Unit
) {
    val actions = cardActionsFor(card, isNotepad)
    if (actions.isEmpty()) return
    val theme = LocalRFTheme.current
    BackHandler { onAction(ChatAction.Dismiss) }
    val gap = theme.gap
    val entries = actions.map { action ->
        when (action) {
            MessageAction.REPLY -> KitMenuEntry(stringResource(R.string.ui_reply), "reply")
            MessageAction.TRANSCRIBE_VOICE -> KitMenuEntry(stringResource(R.string.voice_transcribe_action), "languages")
            MessageAction.HIDE_TRANSCRIPT -> KitMenuEntry(stringResource(R.string.voice_transcribe_hide), "eye-off")
            MessageAction.SHOW_TRANSCRIPT -> KitMenuEntry(stringResource(R.string.voice_transcribe_show), "message-square-text")
            MessageAction.COPY_TRANSCRIPT -> KitMenuEntry(stringResource(R.string.voice_transcribe_copy), "copy")
            MessageAction.SAVE_TO_NOTEPAD -> KitMenuEntry(stringResource(R.string.notepad_save_action), "bookmark")
            MessageAction.DELETE_FOR_ME -> KitMenuEntry(
                stringResource(R.string.ui_delete_for_me),
                "trash-2",
                danger = true,
                groupBefore = true
            )
            else -> KitMenuEntry(
                stringResource(R.string.ui_delete_for_everyone),
                "trash-2",
                danger = true,
                groupBefore = isNotepad
            )
        }
    }
    Box(
        Modifier
            .matchParentSize()
            .background(theme.scrim)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onAction(ChatAction.Dismiss) }
            .testTag("message-actions-scrim")
    )
    var picker by remember(card.id) { mutableStateOf(false) }
    val covered = LocalAppLockCovered.current
    LaunchedEffect(covered) { if (covered) picker = false }
    if (picker && !covered) {
        ChatEmojiPickerSheet(
            existingReactions = card.reactions,
            bottomInset = bottomInset,
            onPick = {
                picker = false
                onAction(ChatAction.React(it, card.id))
            },
            onClose = { picker = false }
        )
        return
    }
    AnchoredActions(
        anchor,
        card.own,
        gap.dp,
        Modifier.matchParentSize().windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom)).testTag("message-actions")
    ) {
        ChatFloatingReactionPill(
            existingReactions = card.reactions,
            onPickEmoji = { onAction(ChatAction.React(it, card.id)) },
            onOpenPicker = { picker = true }
        )
        CardView(card, cap, Modifier.widthIn(max = cap), onAction = {})
        KitContextMenu(
            entries,
            { index ->
                onAction(
                    when (actions[index]) {
                        MessageAction.REPLY -> ChatAction.Reply
                        MessageAction.SAVE_TO_NOTEPAD -> ChatAction.SaveToNotepad(card.id)
                        MessageAction.DELETE_FOR_ME -> ChatAction.DeleteForMe
                        else -> ChatAction.DeleteForEveryone
                    }
                )
            },
            tag = "message-menu"
        )
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.MessageActions(
    row: MessageItem,
    state: ChatState,
    stamps: Stamps,
    anchor: Rect?,
    cap: Dp,
    bottomInset: WindowInsets,
    onAction: (ChatAction) -> Unit,
    onSelectText: (String) -> Unit
) {
    val theme = LocalRFTheme.current
    BackHandler { onAction(ChatAction.Dismiss) }
    val gap = theme.gap
    val own = row.own
    val actions = actionsFor(row, state.mls != null, state.isNotepad)
    val entries = actions.map { action ->
        when (action) {
            MessageAction.REPLY -> KitMenuEntry(stringResource(R.string.ui_reply), "reply")
            MessageAction.TRANSCRIBE_VOICE -> KitMenuEntry(stringResource(R.string.voice_transcribe_action), "languages")
            MessageAction.HIDE_TRANSCRIPT -> KitMenuEntry(stringResource(R.string.voice_transcribe_hide), "eye-off")
            MessageAction.SHOW_TRANSCRIPT -> KitMenuEntry(stringResource(R.string.voice_transcribe_show), "message-square-text")
            MessageAction.COPY_TRANSCRIPT -> KitMenuEntry(stringResource(R.string.voice_transcribe_copy), "copy")
            MessageAction.SAVE_TO_NOTEPAD -> KitMenuEntry(stringResource(R.string.notepad_save_action), "bookmark")
            MessageAction.FORWARD -> KitMenuEntry(stringResource(R.string.chat_action_forward), "forward")
            MessageAction.COPY -> KitMenuEntry(stringResource(R.string.chat_action_copy), "copy")
            MessageAction.SELECT_TEXT -> KitMenuEntry(stringResource(R.string.chat_action_select_text), "type")
            MessageAction.EDIT -> KitMenuEntry(stringResource(R.string.ui_edit), "pencil")
            MessageAction.DELETE_FOR_ME -> KitMenuEntry(
                stringResource(R.string.ui_delete_for_me),
                "trash-2",
                danger = true,
                groupBefore = true
            )
            MessageAction.DELETE_FOR_EVERYONE -> KitMenuEntry(
                stringResource(
                    when {
                        state.isNotepad -> R.string.chat_delete
                        state.mls != null -> R.string.group_delete_action
                        else -> R.string.ui_delete_for_everyone
                    }
                ),
                "trash-2",
                danger = true,
                groupBefore = state.isNotepad || state.mls != null
            )
            MessageAction.DISCARD -> KitMenuEntry(stringResource(R.string.chat_discard), "trash-2", danger = true, groupBefore = true)
            MessageAction.DELETE_SEND -> KitMenuEntry(
                stringResource(R.string.ui_delete_for_everyone),
                "trash-2",
                danger = true,
                groupBefore = true
            )
            MessageAction.REMOVE -> KitMenuEntry(
                stringResource(R.string.chat_remove_from_phone),
                "trash-2",
                danger = true,
                groupBefore = true
            )
        }
    }
    Box(
        Modifier
            .matchParentSize()
            .background(theme.scrim)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onAction(ChatAction.Dismiss) }
            .testTag("message-actions-scrim")
    )
    val reactions = !row.deleted && !row.placeholder && row.delivery == null &&
        row.groupDelivery == null && row.line == null && state.mls?.readOnly == null
    var picker by remember(row.id) { mutableStateOf(false) }
    // The sheet closes when the app-lock cover rises, so it is not there after unlock either.
    val covered = LocalAppLockCovered.current
    LaunchedEffect(covered) { if (covered) picker = false }
    if (picker && !covered) {
        ChatEmojiPickerSheet(
            existingReactions = row.reactions,
            bottomInset = bottomInset,
            onPick = {
                picker = false
                onAction(ChatAction.React(it))
            },
            onClose = { picker = false }
        )
        return
    }
    val provenance = row.sourceLabel?.takeIf { it.isNotBlank() && !row.deleted }?.let {
        stringResource(R.string.notepad_saved_from, Bidi.sanitize(it, UntrustedKind.Name))
    }
    AnchoredActions(
        anchor,
        own,
        gap.dp,
        Modifier.matchParentSize().windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom)).testTag("message-actions")
    ) {
        if (reactions) {
            ChatFloatingReactionPill(
                existingReactions = row.reactions,
                onPickEmoji = { onAction(ChatAction.React(it)) },
                onOpenPicker = { picker = true }
            )
        } else {
            Spacer(Modifier)
        }
        if (isStickerMessage(row)) {
            StickerMessage(row, own, state.groupId != null, stamps.time(row.sentAt), onAction = {})
        } else if (row.card != null) {
            GroupCardMessage(row, row.card, own, state.groupId != null, stamps, cap, onAction = {})
        } else if (row.attachments.isNotEmpty()) {
            val text = (row.content as? UiText.Data)?.value
            val hasCaption = !text.isNullOrBlank()
            Column(
                horizontalAlignment = if (own) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy((gap * QUARTER).dp)
            ) {
                Attachments(
                    items = row.attachments,
                    own = own,
                    time = stamps.time(row.sentAt),
                    cap = cap,
                    onAction = {},
                    row = row,
                    group = state.groupId != null,
                    showFooterMeta = !hasCaption,
                    provenance = if (!hasCaption) provenance else null
                )
                if (hasCaption) {
                    Bubble(row, own, state.groupId != null, stamps, cap, provenance = provenance)
                }
            }
        } else {
            Bubble(row, own, state.groupId != null, stamps, null, provenance = provenance)
        }
        KitContextMenu(entries, { index ->
            when (actions[index]) {
                MessageAction.SELECT_TEXT -> {
                    val text = (row.content as? UiText.Data)?.value
                    onAction(ChatAction.Dismiss)
                    if (text != null) onSelectText(text)
                }
                else -> onAction(
                    when (actions[index]) {
                        MessageAction.REPLY -> ChatAction.Reply
                        MessageAction.TRANSCRIBE_VOICE -> ChatAction.TranscribeVoiceNote(
                            row.id,
                            force = row.voiceTranscript is VoiceTranscriptUiState.NoSpeech ||
                                row.voiceTranscript is VoiceTranscriptUiState.Failed
                        )
                        MessageAction.HIDE_TRANSCRIPT, MessageAction.SHOW_TRANSCRIPT ->
                            ChatAction.ToggleVoiceTranscript(row.id)
                        MessageAction.COPY_TRANSCRIPT -> ChatAction.CopyVoiceTranscript(row.id)
                        MessageAction.SAVE_TO_NOTEPAD -> ChatAction.SaveToNotepad(row.id)
                        MessageAction.FORWARD -> ChatAction.Forward()
                        MessageAction.COPY -> ChatAction.Copy
                        MessageAction.SELECT_TEXT -> ChatAction.Dismiss
                        MessageAction.EDIT -> ChatAction.Edit
                        MessageAction.DELETE_FOR_ME -> ChatAction.DeleteForMe
                        MessageAction.DELETE_FOR_EVERYONE -> ChatAction.DeleteForEveryone
                        MessageAction.DISCARD -> ChatAction.Discard(row.id)
                        MessageAction.DELETE_SEND -> ChatAction.DeleteSend(row.id)
                        MessageAction.REMOVE -> ChatAction.RemoveFromPhone(row.id)
                    }
                )
            }
        }, tag = "message-menu")
    }
}

/**
 * Places the reaction bar, the bubble copy and the menu so the copy covers the pressed bubble (board
 * MOB-B03), shifted only as far as needed to keep the whole group on screen. Without an anchor the group
 * sits at the bottom edge.
 */
@Composable
private fun AnchoredActions(anchor: Rect?, own: Boolean, gap: Dp, modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val inner = loose.copy(maxWidth = (constraints.maxWidth - 2 * gap.roundToPx()).coerceAtLeast(0))
        val placeables = measurables.map { it.measure(inner) }
        val (bar, copy, menu) = placeables
        val spacing = (gap / 2).roundToPx()
        val edge = gap.roundToPx()
        val total = bar.height + spacing + copy.height + spacing + menu.height
        val bubbleTop = anchor?.top?.toInt() ?: (constraints.maxHeight - edge - menu.height - spacing - copy.height)
        val desired = bubbleTop - bar.height - spacing
        val top = desired.coerceAtMost(constraints.maxHeight - edge - total).coerceAtLeast(edge)
        layout(constraints.maxWidth, constraints.maxHeight) {
            fun x(width: Int) = if (own) constraints.maxWidth - edge - width else edge
            var y = top
            bar.placeRelative(x(bar.width), y)
            y += bar.height + spacing
            copy.placeRelative(x(copy.width), y)
            y += copy.height + spacing
            menu.placeRelative(x(menu.width), y)
        }
    }
}

/** Locale-aware time-only stamps and date chip labels, formatted from typed epoch seconds. */
@Immutable
private class Stamps(private val clock: Clock, locale: Locale, hour24: Boolean) {
    val zone: ZoneId = clock.zone

    // The device 12/24-hour setting decides the hour cycle; the locale decides the pattern around it.
    private val timeFormat = DateTimeFormatter.ofPattern(
        android.text.format.DateFormat.getBestDateTimePattern(locale, if (hour24) HOUR_24 else HOUR_12),
        locale
    )
    private val dateFormat = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)

    fun time(epochSeconds: Long?): String? =
        epochSeconds?.takeIf { it > 0L }?.let { Instant.ofEpochSecond(it).atZone(zone).format(timeFormat) }

    fun day(date: LocalDate, today: String, yesterday: String): String {
        val now = LocalDate.now(clock)
        return when (date) {
            now -> today
            now.minusDays(1) -> yesterday
            else -> date.format(dateFormat)
        }
    }
}

@Composable
private fun rememberStamps(clock: Clock): Stamps {
    val locale = LocalConfiguration.current.locales[0]
    val hour24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    return remember(clock, locale, hour24) { Stamps(clock, locale, hour24) }
}

private const val AVATAR = 36f
private const val HEADER_HEIGHT = 60f
private const val HALF = 0.5f
private const val QUARTER = 0.25f
private const val INLINE_APPROVAL_PAD_SCALE = 0.75f
private const val INLINE_APPROVAL_HAIRLINE = 0.75f
private const val INLINE_APPROVAL_ICON = 16f
private const val CARD_QUOTE_ICON = 14f
private const val MENTION_OVERLAY_MAX_HEIGHT = 224f
private const val MENTION_OVERLAY_ELEVATION_SCALE = 0.25f
private const val MENTION_AVATAR = 32f
private const val SELECT_TEXT_LINE = 1.45f
private const val REACTION_PILL_MIN_HEIGHT = 26f
private const val REACTION_PILL_MIN_WIDTH = 42f
private const val REACTION_PILL_STROKE = 0.75f
private const val REACTION_PILL_H_PAD_SCALE = 0.625f
private const val REACTION_PILL_V_PAD_SCALE = 0.1875f
private const val REACTION_PILL_GAP_SCALE = 0.375f
private const val REACTION_PILL_INNER_GAP_SCALE = 0.25f
private const val REACTION_PILL_TEXT_LINE = 1.2f
private const val TRAY_MAX_FRACTION = 0.48f
private const val TRAY_MIN_HEIGHT = 160f
private const val MESSAGE_SPACE = .625f
private const val CHIP_SPACE = .125f
private const val EVENT_RUN_SPACE = .25f
private const val EVENT_EDGE_SPACE = .5f
private const val OLDER_PREFETCH = 8

// Skeletons for the best localized pattern: hour (0-23) or hour (1-12) with minutes.
private val HOUR_24 = charArrayOf('H', 'm').concatToString()
private const val HOUR_12 = "hm"

/** The confirmation of "Delete for everyone" in an MLS group: nothing is deleted until the Delete tap. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.GroupDeleteConfirm(bottomInset: WindowInsets, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val cancelFocus = rememberCancelFocus()
    BackHandler { onAction(ChatAction.CancelDelete) }
    Box(
        Modifier
            .matchParentSize()
            .background(theme.scrim)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onAction(ChatAction.CancelDelete) }
            .testTag("mls-delete-scrim")
    )
    Column(
        Modifier.align(
            Alignment.BottomCenter
        ).fillMaxWidth().background(theme.overlay, sheetShape(theme.radius_sheet))
            .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
            .padding(theme.gap.dp)
            .confirmPane(stringResource(R.string.group_delete_title)).testTag("mls-delete-confirm"),
        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
    ) {
        org.ramflux.designsystem.kit.KitSheetHandle()
        org.ramflux.designsystem.kit.KitSheetTitle(stringResource(R.string.group_delete_title))
        KitButton(
            stringResource(R.string.group_delete_confirm),
            { onAction(ChatAction.ConfirmDelete) },
            Modifier.fillMaxWidth(),
            kind = KitButtonKind.Destructive,
            tag = "mls-delete"
        )
        KitButton(
            stringResource(R.string.group_delete_cancel),
            { onAction(ChatAction.CancelDelete) },
            Modifier.fillMaxWidth().cancelFirst(cancelFocus),
            kind = KitButtonKind.Secondary,
            tag = "mls-delete-cancel"
        )
    }
}

/** Telegram-style floating inline `@` mention autocomplete anchored directly above the composer. */
@Composable
private fun MlsInlineMentionOverlay(sheet: MentionSheet, onAction: (ChatAction) -> Unit, modifier: Modifier = Modifier) {
    if (LocalAppLockCovered.current || sheet.rows.isEmpty()) return
    val theme = LocalRFTheme.current
    val locale = LocalConfiguration.current.locales[0]
    val mentionLabel = stringResource(R.string.group_chat_mention)
    val unnamedFallback = stringResource(R.string.chat_member_fallback)
    BackHandler { onAction(ChatAction.MentionClose) }
    val listState = rememberLazyListState()
    val nearEnd by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - OLDER_PREFETCH
        }
    }
    LaunchedEffect(nearEnd, sheet.hasMore, sheet.rows.size) {
        if (nearEnd && sheet.hasMore && !sheet.loading) onAction(ChatAction.MentionMore)
    }
    val shape = RoundedCornerShape(theme.radius_menu.dp)
    Column(
        modifier
            .heightIn(max = MENTION_OVERLAY_MAX_HEIGHT.dp)
            .shadow((theme.gap * MENTION_OVERLAY_ELEVATION_SCALE).dp, shape, clip = false)
            .clip(shape)
            .background(theme.overlay)
            .border(Dp.Hairline, theme.overlay_border, shape)
            .semantics { contentDescription = mentionLabel }
            .testTag("mls-mention-overlay")
    ) {
        LazyColumn(Modifier.fillMaxWidth(), state = listState) {
            items(sheet.rows.size, key = { index -> sheet.rows[index].anchor }, contentType = { "member" }) { index ->
                val row = sheet.rows[index]
                val cleanDisplay = row.display?.let { Bidi.sanitize(it, UntrustedKind.Name) }?.takeIf { it.isNotBlank() }
                val label = cleanDisplay ?: unnamedFallback
                val initial = cleanDisplay?.let { String(Character.toChars(it.codePointAt(0))).uppercase(locale) }.orEmpty()
                val handle = row.handle?.let { Bidi.sanitize(it, UntrustedKind.Name) }?.takeIf { it.isNotBlank() }
                KitRow(
                    label = label,
                    onClick = { onAction(ChatAction.MentionPick(row.anchor, unnamedFallback)) },
                    leading = {
                        KitAvatar(
                            label = initial,
                            size = MENTION_AVATAR,
                            kind = if (row.ai) KitAvatarKind.Agent else KitAvatarKind.Person
                        )
                    },
                    value = handle,
                    trailing = KitRowTrailing.None,
                    divider = index < sheet.rows.lastIndex,
                    peer = cleanDisplay != null,
                    ai = row.ai,
                    singleLineLabel = true,
                    testTag = "mls-mention-row"
                )
            }
        }
    }
}
