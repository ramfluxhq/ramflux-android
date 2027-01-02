// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.MlsCreateState
import org.ramflux.data.MlsDescriptionError
import org.ramflux.data.MlsGroupDeepLink
import org.ramflux.data.MlsGroupDescription
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsScreenEvents
import org.ramflux.data.createInviteNow

/**
 * The create form. One tap makes one `group.create` in the session; the group opens only with the `group_id` the call returned
 * (S6). Optional selected contacts receive an invite link via DM after creation.
 */
@HiltViewModel
class MlsCreateViewModel private constructor(
    private val session: MlsGroupSession,
    private val contacts: ContactDirectoryRepository?,
    private val messages: MessageHistoryRepository?,
    @Suppress("UNUSED_PARAMETER") marker: Unit
) : ViewModel() {
    constructor(session: MlsGroupSession) : this(session, null, null, Unit)

    @Inject constructor(
        session: MlsGroupSession,
        contacts: ContactDirectoryRepository,
        messages: MessageHistoryRepository
    ) : this(session, contacts, messages, Unit)

    private val account = MutableStateFlow<String?>(null)
    private val form = MutableStateFlow(MlsCreateUi())
    private val inviting = MutableStateFlow(false)
    private val channel = MlsScreenEvents<MlsCreateEvent>()
    val events = channel.flow

    /** This form made a tap that is still waiting for its result; another form's created group is not opened by this one. */
    private var waiting = false
    private var lockWatch: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private val remote = account.flatMapLatest { id -> if (id == null) flowOf(MlsCreateState()) else session.create(id) }

    val state: StateFlow<MlsCreateUi> = combine(form, remote, inviting) { form, remote, sendingInvites ->
        val trimmedDesc = MlsGroupDescription.trimPreservingNewlines(form.description)
        val localDescError = when {
            MlsGroupDescription.hasInvalidControlChars(form.description) -> MlsDescriptionError.INVALID
            MlsGroupDescription.codePoints(trimmedDesc) > MlsGroupDescription.MAX_CHARS -> MlsDescriptionError.TOO_LONG
            else -> null
        }
        form.copy(
            creating = remote.creating || sendingInvites,
            nameError = remote.nameError,
            descriptionError = localDescError,
            failure = remote.failure
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), MlsCreateUi())

    init {
        viewModelScope.launch {
            remote.collect { create ->
                val created = create.created
                val id = account.value
                if (created != null && id != null && waiting) {
                    waiting = false
                    val selectedRoots = form.value.contacts.filter { it.selected }.map { it.root }
                    if (selectedRoots.isNotEmpty() && contacts != null && messages != null) {
                        inviting.value = true
                        try {
                            sendInvitesToContacts(id, created.groupId, selectedRoots)
                        } finally {
                            inviting.value = false
                        }
                    }
                    session.createHandled(id)
                    channel.send(MlsCreateEvent.Created(id, created.groupId))
                }
            }
        }
    }

    fun onAction(action: MlsCreateAction) {
        val id = account.value
        when (action) {
            is MlsCreateAction.Open -> {
                if (account.value != action.account) {
                    // Another account's form: the typed name, the approval choice and the waiting tap stay with the old one.
                    form.value = MlsCreateUi()
                    inviting.value = false
                    waiting = false
                    channel.reopened()
                    loadContacts(action.account)
                }
                account.value = action.account
                lockWatch?.cancel()
                lockWatch = dropOnLock(session, action.account) {
                    // The lock or a change of account drops the form and the waiting tap, and the screen closes.
                    form.value = MlsCreateUi()
                    inviting.value = false
                    waiting = false
                    channel.lockBack(MlsCreateEvent.Back)
                }
            }
            is MlsCreateAction.Name -> form.value = form.value.copy(name = action.text)
            is MlsCreateAction.Description -> form.value = form.value.copy(
                description = MlsGroupDescription.sanitizeDraft(action.text)
            )
            is MlsCreateAction.Approval -> form.value = form.value.copy(approval = action.on)
            is MlsCreateAction.ToggleContact -> form.value = form.value.copy(
                contacts = form.value.contacts.map {
                    if (it.id == action.id) it.copy(selected = !it.selected) else it
                }.toImmutableList()
            )
            MlsCreateAction.Submit -> if (id != null) {
                val current = form.value
                waiting = true
                session.createGroup(id, current.name, current.approval, current.description)
            }
            MlsCreateAction.Back -> channel.send(MlsCreateEvent.Back)
        }
    }

    private fun loadContacts(accountId: String) {
        val repo = contacts ?: return
        viewModelScope.launch {
            val loaded = (repo.contacts(accountId) as? ClientResult.Ready)?.value.orEmpty()
            if (account.value == accountId) {
                val items = loaded.mapNotNull { c ->
                    val root = c.root?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    MlsInviteContactUi(c.id, c.name?.takeIf { it.isNotBlank() } ?: c.principal, root, ai = c.ai)
                }.toImmutableList()
                form.value = form.value.copy(contacts = items)
            }
        }
    }

    private suspend fun sendInvitesToContacts(accountId: String, groupId: String, roots: List<String>) {
        val repo = contacts ?: return
        val msgRepo = messages ?: return
        val invite = (
            session.createInviteNow(accountId, groupId, roots.size.coerceAtLeast(10), INVITE_TTL_SECS)
                as? ClientResult.Ready
            )?.value ?: return
        val deepLink = MlsGroupDeepLink.asDeepLink(invite.link)
        roots.forEach { root ->
            val convo = (repo.conversation(accountId, root) as? ClientResult.Ready)?.value ?: return@forEach
            msgRepo.send(accountId, convo, deepLink, UUID.randomUUID().toString())
        }
    }

    private companion object {
        const val STOP_MS = 5_000L
        const val INVITE_TTL_SECS = 7L * 86_400L
    }
}
