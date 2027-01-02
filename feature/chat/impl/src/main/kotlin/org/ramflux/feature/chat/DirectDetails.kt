// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ramflux.data.AvatarRepository
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.ContactIdentityRepository
import org.ramflux.data.ConversationSecurity
import org.ramflux.data.IdentitySignal
import org.ramflux.data.IdentityState
import org.ramflux.data.MediaRepository
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.NoOpAvatarRepository
import org.ramflux.data.NotepadSpec
import org.ramflux.data.SecurityState
import org.ramflux.data.UnavailableContactIdentity
import org.ramflux.data.UnavailableMediaRepository
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitNotepadAvatar
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSectionCard
import org.ramflux.designsystem.kit.KitSkeletonRow
import org.ramflux.designsystem.kit.KitSwitch
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.LtrCode
import org.ramflux.designsystem.render
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R

/** The details of a direct conversation: the contact, mute, the encryption section, media and storage. */
@Immutable data class DirectDetailsState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val conversationId: String = "",
    /** Peer-controlled: the contact's name, or the chat's title when no contact matches. */
    val name: String = "",
    val peerAvatarPath: String? = null,
    val ai: Boolean = false,
    /** Null when the directory row does not report it. */
    val muted: Boolean? = null,
    val muting: Boolean = false,
    /** The peer's `identity_state`; [IdentityState.UNKNOWN] is shown as a first sighting, with no badge. */
    val identity: IdentityState = IdentityState.UNKNOWN,
    /** `conversation.security`; null while the SDK does not answer it. */
    val security: ConversationSecurity? = null,
    /** False when the conversation names no peer whose identity could be read. */
    val peerKnown: Boolean = false,
    /** Decrypted media of this conversation held on this phone, in bytes. */
    val storageBytes: Long? = null,
    val confirmClear: Boolean = false,
    val problem: UiText? = null,
    val isNotepad: Boolean = false
)

sealed interface DirectDetailsAction {
    data class SetMuted(val muted: Boolean) : DirectDetailsAction
    data object ClearRequested : DirectDetailsAction
    data object ClearCancelled : DirectDetailsAction
    data object ClearConfirmed : DirectDetailsAction
}

@HiltViewModel
class DirectDetailsViewModel @Inject constructor(
    private val history: MessageHistoryRepository,
    private val contacts: ContactDirectoryRepository,
    private val session: ClientSessionRepository,
    private val media: MediaRepository,
    private val identity: ContactIdentityRepository,
    private val avatars: AvatarRepository
) : ViewModel() {
    /** For hosts that keep no avatars or media (tests and previews). */
    constructor(
        history: MessageHistoryRepository,
        contacts: ContactDirectoryRepository,
        session: ClientSessionRepository,
        media: MediaRepository = UnavailableMediaRepository(),
        identity: ContactIdentityRepository = UnavailableContactIdentity
    ) : this(history, contacts, session, media, identity, NoOpAvatarRepository)

    private data class Target(val account: String, val conversation: String, val generation: Long)

    private var target: Target? = null
    private var job: Job? = null
    private var watching: Job? = null
    private val local = MutableStateFlow(DirectDetailsState())
    val state: StateFlow<DirectDetailsState> = local.asStateFlow()

    /** Reads the details of [conversation]; [title] and cached metadata render immediately on frame 0 while refreshing concurrently. */
    fun open(account: String, conversation: String, title: String?) {
        val status = session.status.value
        if (status.phase != ClientPhase.OPEN) return
        val opened = Target(account, conversation, status.generation)
        target = opened
        job?.cancel()
        watching?.cancel()
        val initialNotepad = NotepadSpec.isNotepadId(conversation)
        val cachedHeader = if (initialNotepad) null else history.cachedHeader(account, conversation)
        val cachedNotepad = initialNotepad || cachedHeader?.isNotepad == true
        val cachedPeer = if (cachedNotepad) null else cachedHeader?.peer
        val cachedAvatar = if (cachedNotepad) {
            null
        } else {
            cachedPeer?.let { avatars.cachedContactPath(account, it) }
                ?: cachedHeader?.peerPrincipalId?.let { avatars.cachedContactPath(account, it) }
        }
        val cachedStorage = media.cachedStorage(account)?.conversations
            ?.firstOrNull { it.conversation == conversation }?.bytes
        val initialName = if (cachedNotepad) {
            NotepadSpec.DEFAULT_TITLE
        } else {
            cachedHeader?.title?.takeIf { it.isNotBlank() } ?: title.orEmpty()
        }
        local.value = DirectDetailsState(
            loading = false,
            refreshing = true,
            conversationId = conversation,
            name = initialName,
            peerAvatarPath = cachedAvatar,
            ai = !cachedNotepad && cachedHeader?.ai == true,
            muted = if (cachedNotepad) null else cachedHeader?.muted,
            peerKnown = !cachedNotepad && cachedPeer != null,
            security = if (cachedNotepad) ConversationSecurity(SecurityState.OK, 0L, 0, false, null) else null,
            storageBytes = cachedStorage,
            isNotepad = cachedNotepad
        )
        job = viewModelScope.launch {
            var resolvedContactName = false
            coroutineScope {
                fun launchPeerLoads(peer: String) {
                    watch(opened, peer)
                    launch {
                        val contact = (contacts.contacts(account) as? ClientResult.Ready)
                            ?.value
                            ?.firstOrNull { it.root == peer || it.principal == peer }
                        val contactName = contact?.name?.takeIf { it.isNotBlank() }
                        if (current(opened) && !local.value.isNotepad && contactName != null) {
                            resolvedContactName = true
                            local.update { it.copy(name = contactName) }
                        }
                    }
                    launch {
                        val avatarPath = (avatars.getContact(account, peer, includeBytes = true) as? ClientResult.Ready)
                            ?.value?.localPath
                        if (current(opened) && !local.value.isNotepad) {
                            local.update { it.copy(peerAvatarPath = avatarPath) }
                        }
                    }
                    launch {
                        val state = (identity.identity(account, peer) as? ClientResult.Ready)?.value?.first
                        if (current(opened) && !local.value.isNotepad && state != null) {
                            local.update { it.copy(identity = state) }
                        }
                    }
                }

                launch {
                    val bytes = media.conversationStorageBytes(account, conversation)
                    if (current(opened)) local.update { it.copy(storageBytes = bytes) }
                }

                if (!cachedNotepad) {
                    launch {
                        val security = (identity.security(account, conversation) as? ClientResult.Ready)?.value
                        if (current(opened) && !local.value.isNotepad && security != null) {
                            local.update { it.copy(security = security) }
                        }
                    }
                }

                if (cachedPeer != null) {
                    launchPeerLoads(cachedPeer)
                }

                launch {
                    val header = history.header(account, conversation)
                    if (!current(opened)) return@launch
                    val facts = (header as? ClientResult.Ready)?.value
                    val notepad = initialNotepad || facts?.isNotepad == true
                    if (facts == null && !notepad) {
                        local.update {
                            it.copy(
                                loading = false,
                                muted = null,
                                problem = uiText(R.string.direct_details_unavailable)
                            )
                        }
                        return@launch
                    }
                    val peer = if (notepad) null else facts?.peer
                    local.update { current ->
                        val headerName = facts?.title?.takeIf { it.isNotBlank() }
                        val nextName = when {
                            notepad -> NotepadSpec.DEFAULT_TITLE
                            resolvedContactName -> current.name
                            headerName != null && current.name.isBlank() -> headerName
                            else -> current.name
                        }
                        current.copy(
                            loading = false,
                            isNotepad = notepad,
                            name = nextName,
                            peerAvatarPath = if (notepad) null else current.peerAvatarPath,
                            ai = !notepad && facts?.ai == true,
                            muted = if (notepad) null else facts?.muted,
                            peerKnown = !notepad && peer != null,
                            identity = if (notepad) IdentityState.UNKNOWN else current.identity,
                            security = if (notepad) ConversationSecurity(SecurityState.OK, 0L, 0, false, null) else current.security
                        )
                    }
                    if (peer != null && peer != cachedPeer) {
                        launchPeerLoads(peer)
                    }
                }
            }
            if (current(opened)) {
                local.update { it.copy(loading = false, refreshing = false) }
            }
        }
    }

    /** Follows the identity events while the details are open: a change or a device update shows without reopening. */
    private fun watch(opened: Target, peer: String) {
        watching?.cancel()
        watching = viewModelScope.launch {
            identity.changes(opened.account).collect { signal ->
                if (!current(opened)) return@collect
                when (signal) {
                    is IdentitySignal.Changed ->
                        if (signal.change.contact == peer) local.update { it.copy(identity = IdentityState.CHANGED) }
                    is IdentitySignal.DevicesChanged ->
                        if (signal.conversation == null || signal.conversation == opened.conversation) {
                            refresh(opened, peer, identityToo = false)
                        }
                    IdentitySignal.Resync -> refresh(opened, peer, identityToo = true)
                }
            }
        }
    }

    private suspend fun refresh(opened: Target, peer: String, identityToo: Boolean) {
        val state = if (identityToo) (identity.identity(opened.account, peer) as? ClientResult.Ready)?.value?.first else null
        val security = (identity.security(opened.account, opened.conversation) as? ClientResult.Ready)?.value
        if (!current(opened)) return
        local.update { it.copy(identity = state ?: it.identity, security = security ?: it.security) }
    }

    fun close() {
        job?.cancel()
        watching?.cancel()
        target = null
        local.value = DirectDetailsState()
    }

    fun onAction(action: DirectDetailsAction) {
        val opened = target ?: return
        when (action) {
            is DirectDetailsAction.SetMuted -> {
                if (local.value.muting || local.value.muted == null) return
                local.update { it.copy(muting = true, problem = null) }
                viewModelScope.launch {
                    val result = history.setMuted(opened.account, opened.conversation, action.muted)
                    if (!current(opened)) return@launch
                    local.update {
                        when (result) {
                            is ClientResult.Ready -> it.copy(muting = false, muted = result.value)
                            else -> it.copy(muting = false, problem = uiText(R.string.direct_details_mute_failed))
                        }
                    }
                }
            }
            DirectDetailsAction.ClearRequested -> if ((local.value.storageBytes ?: 0L) > 0L) local.update { it.copy(confirmClear = true) }
            DirectDetailsAction.ClearCancelled -> local.update { it.copy(confirmClear = false) }
            DirectDetailsAction.ClearConfirmed -> {
                if (!local.value.confirmClear) return
                local.update { it.copy(confirmClear = false) }
                viewModelScope.launch {
                    media.purgeConversation(opened.account, opened.conversation)
                    val bytes = usage(opened.account, opened.conversation)
                    if (current(opened)) local.update { it.copy(storageBytes = bytes) }
                }
            }
        }
    }

    private suspend fun usage(account: String, conversation: String): Long = media.conversationStorageBytes(account, conversation)

    private fun current(opened: Target): Boolean =
        target == opened && session.status.value.phase == ClientPhase.OPEN && session.status.value.generation == opened.generation
}

/** One-shot action requested when returning from pushed [DirectDetailsNavigation] to [ChatNavigation]. */
internal enum class DirectDetailsReturnAction { GALLERY, REVIEW }

internal object DirectDetailsHandoff {
    private val pending = MutableStateFlow<Triple<String, String, DirectDetailsReturnAction>?>(null)

    fun request(account: String, conversation: String, action: DirectDetailsReturnAction) {
        pending.value = Triple(account, conversation, action)
    }

    fun consume(account: String, conversation: String): DirectDetailsReturnAction? {
        val current = pending.value ?: return null
        if (current.first != account || current.second != conversation) return null
        pending.value = null
        return current.third
    }
}

/** Navigation3 destination for direct conversation details, supporting native predictive back. */
@Composable
fun DirectDetailsNavigation(
    accountId: String,
    conversationId: String,
    title: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: DirectDetailsViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(vm, accountId, conversationId, title) {
        vm.open(accountId, conversationId, title)
    }
    DirectDetailsScreen(
        state = state,
        onAction = vm::onAction,
        onGallery = {
            DirectDetailsHandoff.request(accountId, conversationId, DirectDetailsReturnAction.GALLERY)
            onBack()
        },
        onReview = {
            DirectDetailsHandoff.request(accountId, conversationId, DirectDetailsReturnAction.REVIEW)
            onBack()
        },
        onClose = onBack,
        modifier = modifier
    )
}

/**
 * Legacy [BoxScope] overlay wrapper kept for standalone gallery previews; production navigation routes
 * through [DirectDetailsNavigation].
 */
@Composable
fun BoxScope.DirectDetails(
    state: DirectDetailsState,
    onAction: (DirectDetailsAction) -> Unit,
    onGallery: () -> Unit,
    onReview: () -> Unit,
    onClose: () -> Unit
) {
    BackHandler { onClose() }
    DirectDetailsScreen(state, onAction, onGallery, onReview, onClose, Modifier.matchParentSize())
}

/** Carded direct-conversation details page built from [KitPageHeader] and [KitSectionCard]s. */
@Composable
fun DirectDetailsScreen(
    state: DirectDetailsState,
    onAction: (DirectDetailsAction) -> Unit,
    onGallery: () -> Unit,
    onReview: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = LocalRFTheme.current
    Column(modifier.fillMaxSize().background(theme.bg).testTag("direct-details")) {
        KitPageHeader(stringResource(R.string.chat_conversation_details), onBack = onClose, tag = "direct-details-header")
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            if (state.isNotepad || state.name.isNotEmpty() || state.conversationId.isNotEmpty()) {
                var showId by rememberSaveable(state.conversationId) { mutableStateOf(false) }
                val shownName = if (state.isNotepad) stringResource(R.string.notepad_title) else state.name
                val shownSubtitle = if (state.isNotepad) stringResource(R.string.notepad_subtitle) else null
                KitSectionCard {
                    if (shownName.isNotEmpty()) {
                        KitRow(
                            shownName,
                            {},
                            value = shownSubtitle,
                            leading = {
                                if (state.isNotepad) {
                                    KitNotepadAvatar(DETAILS_AVATAR, tag = "direct-details-notepad-avatar")
                                } else {
                                    KitAvatar(
                                        shownName.take(1),
                                        DETAILS_AVATAR,
                                        if (state.ai) KitAvatarKind.Agent else KitAvatarKind.Person,
                                        imagePath = state.peerAvatarPath
                                    )
                                }
                            },
                            trailing = KitRowTrailing.None,
                            locked = true,
                            peer = !state.isNotepad,
                            ai = !state.isNotepad && state.ai,
                            divider = state.conversationId.isNotEmpty(),
                            testTag = "direct-details-name"
                        )
                    }
                    if (state.conversationId.isNotEmpty()) {
                        KitRow(
                            stringResource(R.string.direct_details_conversation_id),
                            { showId = !showId },
                            trailing = KitRowTrailing.None,
                            trailingContent = {
                                KitIcon(
                                    "chevron-down",
                                    DETAILS_DISCLOSURE_ICON,
                                    theme.secondary,
                                    Modifier.rotate(if (showId) DETAILS_ROTATE_UP else 0f)
                                )
                            },
                            divider = showId,
                            testTag = "direct-details-conversation-id-toggle"
                        )
                        if (showId) {
                            SelectionContainer {
                                LtrCode(
                                    state.conversationId,
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = theme.gap.dp, vertical = (theme.gap * DETAILS_HALF).dp)
                                        .testTag("direct-details-conversation-id")
                                )
                            }
                        }
                    }
                }
            }
            if (state.loading) {
                KitSectionCard {
                    repeat(DETAILS_SKELETONS) { KitSkeletonRow(it) }
                }
            }
            state.problem?.let { KitTipBar(it.render(), "circle-alert") }
            if (!state.loading) {
                val muted = if (state.isNotepad) null else state.muted
                if (muted != null) {
                    KitSectionCard {
                        KitRow(
                            stringResource(R.string.direct_details_mute),
                            { if (!state.muting) onAction(DirectDetailsAction.SetMuted(!muted)) },
                            icon = "bell-off",
                            trailing = KitRowTrailing.None,
                            trailingContent = {
                                KitSwitch(
                                    muted,
                                    { onAction(DirectDetailsAction.SetMuted(it)) },
                                    enabled = !state.muting,
                                    label = stringResource(R.string.direct_details_mute)
                                )
                            },
                            divider = false,
                            testTag = "direct-details-mute"
                        )
                    }
                }
                EncryptionSection(state, onReview)
                KitSectionCard {
                    val bytes = state.storageBytes
                    KitRow(
                        stringResource(R.string.gallery_title),
                        onGallery,
                        icon = "images",
                        divider = bytes != null,
                        testTag = "direct-details-gallery"
                    )
                    if (bytes != null) {
                        val size = sizeText(LocalContext.current, bytes)
                        KitRow(
                            stringResource(R.string.direct_details_storage),
                            {},
                            icon = "hard-drive",
                            value = size,
                            trailing = KitRowTrailing.None,
                            locked = true,
                            divider = bytes > 0L,
                            testTag = "direct-details-storage"
                        )
                        if (bytes > 0L) {
                            if (state.confirmClear) {
                                Column(
                                    Modifier.fillMaxWidth().padding(theme.gap.dp),
                                    verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                                ) {
                                    KitMeta(stringResource(R.string.storage_clear_body), Modifier.fillMaxWidth())
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                                        KitButton(
                                            stringResource(R.string.ui_cancel),
                                            { onAction(DirectDetailsAction.ClearCancelled) },
                                            Modifier.weight(1f),
                                            kind = KitButtonKind.Secondary,
                                            tag = "direct-details-clear-cancel"
                                        )
                                        KitButton(
                                            stringResource(R.string.storage_clear),
                                            { onAction(DirectDetailsAction.ClearConfirmed) },
                                            Modifier.weight(1f),
                                            kind = KitButtonKind.Destructive,
                                            tag = "direct-details-clear-confirm"
                                        )
                                    }
                                }
                            } else {
                                KitRow(
                                    stringResource(R.string.storage_clear_title),
                                    { onAction(DirectDetailsAction.ClearRequested) },
                                    icon = "trash-2",
                                    labelTone = theme.danger,
                                    divider = false,
                                    testTag = "direct-details-clear"
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The encryption section (derived design D-M1-2): the conversation's state line, the peer's device count with the AI marker when
 * the SDK flags one, and the identity row. A changed identity offers "Review"; nothing here compares or marks anything.
 */
@Composable
private fun EncryptionSection(state: DirectDetailsState, onReview: () -> Unit) {
    val theme = LocalRFTheme.current
    KitSectionCard(
        modifier = Modifier.testTag("security-section"),
        title = stringResource(R.string.security_section_title)
    ) {
        val security = state.security
        val hasChanged = state.peerKnown && state.identity == IdentityState.CHANGED
        Column(
            Modifier.fillMaxWidth().padding(theme.gap.dp),
            verticalArrangement = Arrangement.spacedBy((theme.gap / 2).dp)
        ) {
            if (security != null) {
                val line = when (security.state) {
                    SecurityState.OK -> R.string.security_state_ok
                    SecurityState.PENDING -> R.string.security_state_pending
                    SecurityState.RE_ESTABLISHED -> R.string.security_state_re_established
                    SecurityState.UNKNOWN -> null
                }
                if (line != null) KitMeta(stringResource(line), Modifier.fillMaxWidth().testTag("security-state"))
                if (security.peerDevices > 0) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        KitMeta(
                            pluralStringResource(R.plurals.security_devices, security.peerDevices, security.peerDevices),
                            Modifier.testTag("security-devices")
                        )
                        if (security.anyAi) KitAiMarker(Modifier.padding(start = (theme.gap / 2).dp))
                    }
                }
            }
            if (state.peerKnown && !hasChanged) {
                when (state.identity) {
                    IdentityState.VERIFIED -> KitMeta(
                        stringResource(R.string.identity_state_verified),
                        Modifier.fillMaxWidth().testTag("identity-state")
                    )
                    IdentityState.TOFU, IdentityState.UNKNOWN ->
                        KitMeta(stringResource(R.string.identity_state_tofu), Modifier.fillMaxWidth().testTag("identity-state"))
                    IdentityState.CHANGED -> Unit
                }
            }
        }
        if (hasChanged) {
            KitRow(
                stringResource(R.string.identity_state_changed),
                onReview,
                icon = "triangle-alert",
                value = stringResource(R.string.identity_changed_review),
                divider = false,
                testTag = "identity-review"
            )
        }
    }
}

private const val DETAILS_AVATAR = 44f
private const val DETAILS_SKELETONS = 3
private const val DETAILS_DISCLOSURE_ICON = 16f
private const val DETAILS_ROTATE_UP = 180f
private const val DETAILS_HALF = 0.5f
