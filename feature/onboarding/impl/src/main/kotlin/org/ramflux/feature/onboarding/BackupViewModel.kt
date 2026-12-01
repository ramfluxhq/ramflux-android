// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.onboarding

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.ramflux.data.*
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R

/**
 * Restore follows one job id: [VERIFYING] until the SDK reports it `verified` (stream and list), [INSTALL] for the new code or
 * merge confirmation, [INSTALLING] until `done`, then [RESTORED].
 */
enum class BackupStep { LIST, CREATE, PICKING, IMPORTING, RESTORE_PASSPHRASE, VERIFYING, INSTALL, INSTALLING, RESTORED }

@Immutable data class BackupState(
    val freshInstall: Boolean = false,
    /** Null on a fresh install, or before the active account is known. */
    val account: String? = null,
    val ready: Boolean = false,
    val loading: Boolean = false,
    val jobs: ImmutableList<BackupJob> = persistentListOf(),
    val step: BackupStep = BackupStep.LIST,
    /** The verified restore waiting for install; [BackupArchive.merge] picks merge or new account. */
    val verified: BackupJob? = null,
    /** The restore job this screen started or resumed and follows until it is verified or done. */
    val following: String? = null,
    /** The finished restore shown on [BackupStep.RESTORED]. */
    val restored: BackupJob? = null,
    val confirmMerge: Boolean = false,
    val working: Boolean = false,
    val problem: UiText? = null
)

sealed interface BackupAction {
    data class Open(val freshInstall: Boolean) : BackupAction
    data class Visible(val visible: Boolean) : BackupAction
    data object StartCreate : BackupAction
    class SubmitCreate(val passphrase: ErasableBuffer, val repeat: ErasableBuffer) : BackupAction
    data object StartRestore : BackupAction
    data class Picked(val source: Uri?) : BackupAction
    class SubmitVerify(val passphrase: ErasableBuffer) : BackupAction

    /** Resumes a verified restore job from the list. */
    data class Install(val job: String) : BackupAction
    data object Merge : BackupAction
    data object ConfirmMerge : BackupAction
    class InstallNew(val code: ErasableBuffer) : BackupAction
    data class Cancel(val job: String) : BackupAction
    data class Export(val job: String) : BackupAction
    data class Exported(val job: String, val destination: Uri?) : BackupAction
    data object Back : BackupAction

    /** Opens the restored account with the code set at install. */
    data class UnlockRestored(val account: String) : BackupAction

    /** Starts the phrase recovery ceremony (`account.recover.begin`) for a restored account whose networking is pending. */
    data class RecoverNetworking(val account: String) : BackupAction
    data object Finish : BackupAction
}

sealed interface BackupEvent {
    data object PickArchive : BackupEvent
    data class SaveArchive(val job: String, val suggestedName: String) : BackupEvent
    data object Back : BackupEvent
    data class Unlock(val account: String) : BackupEvent
    data class Recover(val account: String) : BackupEvent
}

@HiltViewModel
class BackupViewModel @Inject constructor(
    private val backups: BackupRepository,
    private val accounts: AccountAccessRepository
) : ViewModel() {
    private val local = MutableStateFlow(BackupState())
    val state = local.asStateFlow()
    private val channel = Channel<BackupEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()
    private var opened = false
    private var watch: Job? = null
    private var work: Job? = null

    /** The followed job's install was admitted; a later verified read of it is stale. */
    private var admitted = false

    /** The private copy of a picked archive until its verify job exists. */
    private var imported: String? = null

    fun onAction(action: BackupAction) {
        when (action) {
            is BackupAction.Open -> if (!opened) {
                opened = true
                local.update { it.copy(freshInstall = action.freshInstall, step = if (action.freshInstall) BackupStep.LIST else it.step) }
                viewModelScope.launch { resolve(action.freshInstall) }
            }
            is BackupAction.Visible -> if (action.visible) {
                // Back in the foreground: the job list may have moved on (a verified staging can expire) while hidden.
                if (local.value.ready) viewModelScope.launch { reload() }
                watch()
            } else {
                watch?.cancel()
                watch = null
                poll?.cancel()
            }
            BackupAction.StartCreate -> if (!local.value.freshInstall && local.value.account != null) step(BackupStep.CREATE)
            is BackupAction.SubmitCreate -> {
                val account = local.value.account
                val secret = action.passphrase.snapshot().also { action.passphrase.clear() }
                val repeat = action.repeat.snapshot().also { action.repeat.clear() }
                val same = secret.size == repeat.size &&
                    secret.indices.fold(0) { diff, i -> diff or (secret[i].code xor repeat[i].code) } == 0
                repeat.fill('\u0000')
                if (account == null || busy()) {
                    secret.fill('\u0000')
                    return
                }
                if (!same) {
                    secret.fill('\u0000')
                    local.update { it.copy(problem = uiText(R.string.backup_passphrase_mismatch)) }
                    return
                }
                if (!ArchivePassphrase.long(secret)) {
                    secret.fill('\u0000')
                    local.update { it.copy(problem = uiText(R.string.backup_passphrase_too_short)) }
                    return
                }
                run { reply(backups.create(account, secret)) { step(BackupStep.LIST) } }
            }
            BackupAction.StartRestore -> if (!busy()) {
                step(BackupStep.PICKING)
                event(BackupEvent.PickArchive)
            }
            is BackupAction.Picked -> {
                val source = action.source
                if (source == null) {
                    step(BackupStep.LIST)
                    return
                }
                step(BackupStep.IMPORTING)
                run {
                    when (val copied = backups.import(source)) {
                        is ClientResult.Ready -> {
                            imported = copied.value
                            step(BackupStep.RESTORE_PASSPHRASE)
                        }
                        is ClientResult.Failed -> local.update { it.copy(step = BackupStep.LIST, problem = copied.problem.backupMessage()) }
                        is ClientResult.Unavailable -> local.update {
                            it.copy(
                                step = BackupStep.LIST,
                                problem = uiText(R.string.backup_unavailable)
                            )
                        }
                    }
                }
            }
            is BackupAction.SubmitVerify -> {
                val archive = imported
                val secret = action.passphrase.snapshot().also { action.passphrase.clear() }
                if (archive == null || busy()) {
                    secret.fill('\u0000')
                    return
                }
                imported = null
                admitted = false
                step(BackupStep.VERIFYING)
                run {
                    // The reply is the job still `verifying`; the preview appears once the stream or the list reads it verified.
                    when (val result = backups.verify(local.value.account, archive, secret)) {
                        is ClientResult.Ready -> {
                            local.update { it.copy(following = result.value.id, problem = null) }
                            follow(listOf(result.value))
                        }
                        is ClientResult.Failed -> local.update { it.copy(step = BackupStep.LIST, problem = result.problem.backupMessage()) }
                        is ClientResult.Unavailable -> local.update {
                            it.copy(
                                step = BackupStep.LIST,
                                problem = uiText(R.string.backup_unavailable)
                            )
                        }
                    }
                }
            }
            is BackupAction.Install -> if (!busy()) {
                local.value.jobs.firstOrNull {
                    it.id == action.job && it.kind == BackupJobKind.RESTORE && it.state == BackupJobState.VERIFIED && it.archive != null
                }
                    ?.let { job ->
                        local.update {
                            it.copy(
                                step = BackupStep.INSTALL,
                                verified = job,
                                confirmMerge = false,
                                problem = null
                            )
                        }
                    }
            }
            BackupAction.Merge -> if (local.value.verified?.archive?.merge == true) local.update { it.copy(confirmMerge = true) }
            BackupAction.ConfirmMerge -> {
                val job = local.value.verified ?: return
                val archive = job.archive ?: return
                if (!local.value.confirmMerge || !archive.merge || busy()) return
                local.update { it.copy(confirmMerge = false) }
                // Merging writes into the existing account named by the archive; the SDK checks it is unlocked here.
                run { installed(backups.install(archive.account, job.id, null)) }
            }
            is BackupAction.InstallNew -> {
                val job = local.value.verified
                val code = action.code.snapshot().also { action.code.clear() }
                if (job == null || job.archive?.merge != false || busy()) {
                    code.fill('\u0000')
                    return
                }
                run { installed(backups.install(null, job.id, code)) }
            }
            // Cancelling works for every job before install (the SDK refuses it while installing); the list then shows it cancelled.
            is BackupAction.Cancel -> if (!busy()) {
                run {
                    reply(backups.cancel(local.value.account, action.job)) {
                        if (local.value.verified?.id == action.job) {
                            local.update { it.copy(step = BackupStep.LIST, verified = null, confirmMerge = false) }
                        }
                    }
                }
            }
            is BackupAction.Export -> local.value.jobs.firstOrNull {
                it.id == action.job && it.kind == BackupJobKind.BACKUP && it.state == BackupJobState.DONE
            }?.let {
                event(BackupEvent.SaveArchive(it.id, "ramflux-backup-" + it.createdAt + ".rfbackup"))
            }
            is BackupAction.Exported -> {
                val destination = action.destination ?: return
                run {
                    when (val saved = backups.export(action.job, destination)) {
                        is ClientResult.Ready -> local.update { it.copy(problem = uiText(R.string.backup_saved)) }
                        is ClientResult.Failed -> local.update { it.copy(problem = saved.problem.backupMessage()) }
                        is ClientResult.Unavailable -> local.update { it.copy(problem = uiText(R.string.backup_unavailable)) }
                    }
                }
            }
            is BackupAction.UnlockRestored -> if (local.value.restored?.installedAccount == action.account) {
                event(
                    BackupEvent.Unlock(action.account)
                )
            }
            is BackupAction.RecoverNetworking -> if (restoredAccounts().contains(action.account)) event(BackupEvent.Recover(action.account))
            BackupAction.Finish -> local.update { it.copy(step = BackupStep.LIST, restored = null) }
            BackupAction.Back -> when (local.value.step) {
                BackupStep.LIST -> {
                    discardImport()
                    event(BackupEvent.Back)
                }
                // The verified job stays in the list with Install and Cancel; leaving the step does not consume it.
                BackupStep.INSTALL -> if (!busy()) {
                    local.update {
                        it.copy(
                            step = BackupStep.LIST,
                            verified = null,
                            following = null,
                            confirmMerge = false,
                            problem = null
                        )
                    }
                }
                // The job keeps running; the screen still follows it and opens the next step when it gets there.
                BackupStep.VERIFYING, BackupStep.INSTALLING -> if (!busy()) step(BackupStep.LIST)
                BackupStep.RESTORED -> local.update { it.copy(step = BackupStep.LIST, restored = null) }
                else -> if (!busy()) {
                    discardImport()
                    step(BackupStep.LIST)
                }
            }
        }
    }

    private suspend fun resolve(freshInstall: Boolean) {
        if (freshInstall) {
            local.update { it.copy(account = null, ready = true) }
        } else {
            when (val listed = accounts.list()) {
                is ClientResult.Ready -> {
                    val active = listed.value.accounts.find { it.id == listed.value.activeId && it.unlocked }?.id
                    local.update {
                        it.copy(
                            account = active,
                            ready = active != null,
                            problem = if (active == null) uiText(R.string.backup_account_needed) else null
                        )
                    }
                }
                is ClientResult.Failed -> local.update { it.copy(problem = listed.problem.backupMessage()) }
                is ClientResult.Unavailable -> local.update { it.copy(problem = uiText(R.string.backup_unavailable)) }
            }
        }
        if (local.value.ready) {
            reload()
            if (watch == null) watch()
        }
    }

    /**
     * Follows the backup-job stream while the screen is shown; each change rereads the bounded job list. Backup jobs
     * are daemon-scoped events, which the account's journal subscription (`bus.subscribe`) does not carry, so while a
     * job is running the list is also reread every [JOB_POLL_MS].
     */
    private fun watch() {
        if (!local.value.ready || watch?.isActive == true) return
        val account = local.value.account
        watch = viewModelScope.launch {
            backups.changes(account).collect { change ->
                if (change is ClientResult.Ready) {
                    reload()
                } else if (change is ClientResult.Failed) local.update { it.copy(problem = change.problem.backupMessage()) }
            }
        }
        pollWhileRunning()
    }

    private var poll: Job? = null

    /** Rereads the list every [JOB_POLL_MS] while a job runs and the stream is followed; stops once all have ended. */
    private fun pollWhileRunning() {
        if (poll?.isActive == true || watch?.isActive != true || local.value.jobs.none { it.state.running }) return
        poll = viewModelScope.launch {
            while (watch?.isActive == true && local.value.jobs.any { it.state.running }) {
                delay(JOB_POLL_MS)
                if (watch?.isActive == true) reload()
            }
        }
    }

    private suspend fun reload() {
        local.update { it.copy(loading = true) }
        when (val rows = backups.jobs(local.value.account)) {
            is ClientResult.Ready -> {
                // A restore archive copy is removed as soon as its job ends.
                rows.value.filter { it.kind == BackupJobKind.RESTORE && it.state.terminal }.forEach { backups.discard(it.id) }
                rows.value.filter {
                    it.kind == BackupJobKind.BACKUP && it.state.terminal && it.state != BackupJobState.DONE
                }.forEach { backups.discard(it.id) }
                local.update { it.copy(loading = false, jobs = rows.value.toPersistentList()) }
                follow(rows.value)
                pollWhileRunning()
            }
            is ClientResult.Failed -> local.update { it.copy(loading = false, problem = rows.problem.backupMessage()) }
            is ClientResult.Unavailable -> local.update { it.copy(loading = false, problem = uiText(R.string.backup_unavailable)) }
        }
    }

    /**
     * Moves the followed restore job's screen along with its SDK state: verified opens install (also when the person went
     * back to the list meanwhile), done opens the restored step, a failure returns to the list with its typed message.
     */
    private fun follow(rows: List<BackupJob>) {
        val id = local.value.following ?: return
        val job = rows.firstOrNull { it.id == id } ?: return
        val step = local.value.step
        when (job.state) {
            BackupJobState.VERIFIED -> {
                // Once install was admitted, or on the install steps, a verified row is a stale read or a refused admission.
                val waiting = step == BackupStep.VERIFYING || (step == BackupStep.LIST && !admitted)
                if (job.archive == null || job.kind != BackupJobKind.RESTORE || !waiting) return
                local.update { it.copy(step = BackupStep.INSTALL, verified = job, following = null, confirmMerge = false) }
            }
            BackupJobState.DONE -> local.update {
                if (step == BackupStep.INSTALLING || step == BackupStep.LIST) {
                    it.copy(step = BackupStep.RESTORED, restored = job, verified = null, following = null)
                } else {
                    it.copy(following = null)
                }
            }
            BackupJobState.FAILED -> local.update {
                it.copy(
                    step = if (step in FOLLOWING_STEPS) BackupStep.LIST else step,
                    verified = null,
                    following = null,
                    problem = uiText(backupFailure(job.failure))
                )
            }
            BackupJobState.CANCELLED -> local.update {
                it.copy(step = if (step in FOLLOWING_STEPS) BackupStep.LIST else step, verified = null, following = null)
            }
            else -> Unit
        }
    }

    /**
     * The install reply is the admitted job (`installing`), followed until `done`. A preflight refusal such as
     * `restore_setup_required` leaves the verified job as it was: the install step stays open for a corrected retry.
     */
    private fun installed(result: ClientResult<BackupJob>) {
        when (result) {
            is ClientResult.Ready -> {
                admitted = true
                local.update { it.copy(step = BackupStep.INSTALLING, following = result.value.id, confirmMerge = false, problem = null) }
                follow(listOf(result.value))
            }
            // Still followed: a job the refusal ended (expired staging, for example) returns to the list with its reason.
            is ClientResult.Failed -> local.update { it.copy(following = it.verified?.id, problem = result.problem.backupMessage()) }
            is ClientResult.Unavailable -> local.update { it.copy(problem = uiText(R.string.backup_unavailable)) }
        }
    }

    /** Accounts a restore on this screen installed, which may be offered phrase recovery. */
    private fun restoredAccounts(): Set<String> = buildSet {
        local.value.restored?.installedAccount?.let(::add)
        local.value.jobs.filter { it.kind == BackupJobKind.RESTORE && it.state == BackupJobState.DONE }.mapNotNullTo(
            this
        ) { it.installedAccount }
    }

    private inline fun reply(result: ClientResult<BackupJob>, onReady: (BackupJob) -> Unit) {
        when (result) {
            is ClientResult.Ready -> {
                onReady(result.value)
                local.update { it.copy(problem = null) }
            }
            is ClientResult.Failed -> local.update { it.copy(problem = result.problem.backupMessage()) }
            is ClientResult.Unavailable -> local.update { it.copy(problem = uiText(R.string.backup_unavailable)) }
        }
    }

    private fun run(block: suspend () -> Unit) {
        work = viewModelScope.launch {
            local.update { it.copy(working = true, problem = null) }
            try {
                block()
                reload()
            } finally {
                local.update { it.copy(working = false) }
            }
        }
    }
    private fun busy() = work?.isActive == true
    private fun step(step: BackupStep) = local.update { it.copy(step = step, problem = null) }
    private fun event(event: BackupEvent) {
        viewModelScope.launch { channel.send(event) }
    }
    private fun discardImport() {
        val path = imported ?: return
        imported = null
        viewModelScope.launch { backups.discard(path) }
    }

    override fun onCleared() {
        // The screen is gone: an imported archive that never reached verify is removed now.
        imported?.let { path -> kotlinx.coroutines.runBlocking { backups.discard(path) } }
        imported = null
        super.onCleared()
    }
}

private val FOLLOWING_STEPS = setOf(BackupStep.VERIFYING, BackupStep.INSTALL, BackupStep.INSTALLING)

private fun ClientProblem.backupMessage(): UiText = uiText(
    when (statusName) {
        TOO_LARGE -> R.string.backup_too_large
        "not_six_digits", "trivial_code" -> R.string.backup_code_refused
        null -> if (outcome == ClientOutcome.UNKNOWN) R.string.backup_unknown else R.string.backup_failed
        else -> backupFailure(statusName).takeIf { it != R.string.backup_failed }
            ?: if (outcome == ClientOutcome.UNKNOWN) R.string.backup_unknown else R.string.backup_failed
    }
)

/** The localized message for an SDK refusal or job failure code (`BackupFailureCode`, passphrase policy); never the raw code. */
@androidx.annotation.StringRes
fun backupFailure(code: String?): Int = when (code) {
    PASSPHRASE_TOO_SHORT, "passphrase_too_short" -> R.string.backup_passphrase_too_short
    PASSPHRASE_TOO_COMMON, "common_passphrase" -> R.string.backup_passphrase_too_common
    WEAK_PASSPHRASE -> R.string.backup_weak_passphrase
    PASSPHRASE_MISMATCH -> R.string.backup_passphrase_mismatch
    "wrong_passphrase" -> R.string.backup_wrong_passphrase
    RESTORE_SETUP_REQUIRED -> R.string.backup_restore_setup_required
    "account_locked" -> R.string.backup_account_locked
    "app_locked" -> R.string.backup_failure_app_locked
    "account_busy", "busy", "install_in_progress" -> R.string.backup_failure_busy
    "insufficient_space" -> R.string.backup_failure_space
    "tampered", "truncated", "attachment_mismatch", "identity_rollback" -> R.string.backup_failure_damaged
    "unsupported_version", "schema_reset_required" -> R.string.backup_failure_version
    "unreadable" -> R.string.backup_failure_unreadable
    "not_writable" -> R.string.backup_failure_not_writable
    "attachments_unavailable" -> R.string.backup_failure_attachments
    "interrupted" -> R.string.backup_failure_interrupted
    "staging_expired" -> R.string.backup_failure_expired
    "root_conflict", "object_identity_conflict", "object_ownership_unverified", "object_erased" -> R.string.backup_failure_conflict
    "authorization_rejected" -> R.string.backup_failure_rejected
    "custody_unavailable" -> R.string.backup_failure_custody
    "unknown_job", "invalid_job_phase" -> R.string.backup_failure_job_gone
    else -> R.string.backup_failed
}

private const val JOB_POLL_MS = 2_000L
