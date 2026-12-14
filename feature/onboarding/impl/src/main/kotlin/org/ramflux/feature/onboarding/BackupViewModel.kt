// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentSet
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
    /**
     * The restore jobs whose install outcome is unknown (glossary rule 7): none of them is ever installed again. The set is
     * kept across Back and, through the repository's private record, across a relaunch; a new unknown outcome adds its job
     * and never replaces another. Each job leaves the set on its own, once a successful list read shows it installing,
     * done, failed or cancelled, or once its Discard (cancel) succeeds; while one still reads verified, its only actions
     * are Wait and Discard, then verify the backup again.
     */
    val unknownInstalls: ImmutableSet<String> = persistentSetOf(),
    /** A refusal of the new account code (`restore_setup_required`, a mismatch, a trivial code), shown at the code fields. */
    val codeProblem: UiText? = null,
    /**
     * Accounts of finished new-account restores whose networking is pending and whose `account.status` reports
     * `local_device_authorized == false`: their list row offers networking recovery.
     */
    val recoverable: ImmutableSet<String> = persistentSetOf(),
    /** The account whose networking recovery waits for the person to confirm that other devices may be signed out. */
    val confirmRecover: String? = null,
    val working: Boolean = false,
    val problem: UiText? = null,
    /** Positive/neutral status feedback (such as backup saved or discarded), shown separately from errors. */
    val statusNote: UiText? = null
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

    /** The new account code, entered twice; both buffers are wiped. */
    class InstallNew(val code: ErasableBuffer, val repeat: ErasableBuffer) : BackupAction
    data class Cancel(val job: String) : BackupAction

    /** Removes the private file of a finished backup that was not saved out. */
    data class Discard(val job: String) : BackupAction
    data class Export(val job: String) : BackupAction
    data class Exported(val job: String, val destination: Uri?) : BackupAction
    data object Back : BackupAction

    /** Opens the restored account with the code set at install. */
    data class UnlockRestored(val account: String) : BackupAction

    /**
     * Asks to recover a restored account's networking; [ConfirmRecover] then starts the phrase recovery ceremony
     * (`account.recover.begin`), which may sign out the account's other devices.
     */
    data class RecoverNetworking(val account: String) : BackupAction
    data object ConfirmRecover : BackupAction
    data object DismissRecover : BackupAction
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

    /** The SDK refused `account.backup.jobs` with `CapabilityDenied` on this scope (for example, a secondary device). */
    private var jobsDenied = false

    fun onAction(action: BackupAction) {
        when (action) {
            is BackupAction.Open -> if (!opened) {
                opened = true
                local.update { it.copy(freshInstall = action.freshInstall, step = if (action.freshInstall) BackupStep.LIST else it.step) }
                viewModelScope.launch { resolve(action.freshInstall) }
            }
            is BackupAction.Visible -> if (action.visible) {
                // Back in the foreground: the job list may have moved on (a verified staging can expire) while hidden.
                if (local.value.ready && !jobsDenied) viewModelScope.launch { reload() }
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
            is BackupAction.Install -> if (!busy() && action.job !in local.value.unknownInstalls) {
                local.value.jobs.firstOrNull {
                    it.id == action.job && it.kind == BackupJobKind.RESTORE && it.state == BackupJobState.VERIFIED && it.archive != null
                }
                    ?.let { job ->
                        local.update {
                            it.copy(
                                step = BackupStep.INSTALL,
                                verified = job,
                                confirmMerge = false,
                                codeProblem = null,
                                problem = null
                            )
                        }
                    }
            }
            BackupAction.Merge -> {
                val job = local.value.verified
                if (job?.archive?.merge == true && job.id !in local.value.unknownInstalls) local.update { it.copy(confirmMerge = true) }
            }
            BackupAction.ConfirmMerge -> {
                val job = local.value.verified ?: return
                val archive = job.archive ?: return
                if (!local.value.confirmMerge || !archive.merge || job.id in local.value.unknownInstalls || busy()) return
                local.update { it.copy(confirmMerge = false) }
                if (!stillVerified(job.id)) return
                // Merging writes into the existing account named by the archive; the SDK checks it is unlocked here.
                run { installed(backups.install(archive.account, job.id, null)) }
            }
            is BackupAction.InstallNew -> {
                val job = local.value.verified
                val code = action.code.snapshot().also { action.code.clear() }
                val repeat = action.repeat.snapshot().also { action.repeat.clear() }
                val same = code.size == repeat.size &&
                    code.indices.fold(0) { diff, i -> diff or (code[i].code xor repeat[i].code) } == 0
                repeat.fill('\u0000')
                if (job == null || job.archive?.merge != false || job.id in local.value.unknownInstalls || busy()) {
                    code.fill('\u0000')
                    return
                }
                if (!same) {
                    code.fill('\u0000')
                    local.update { it.copy(codeProblem = uiText(R.string.backup_code_mismatch)) }
                    return
                }
                if (!stillVerified(job.id)) {
                    code.fill('\u0000')
                    return
                }
                run { installed(backups.install(null, job.id, code)) }
            }
            // Cancelling works for every job before install (the SDK refuses it while installing); the list then shows it cancelled.
            is BackupAction.Cancel -> if (!busy()) {
                run {
                    reply(backups.cancel(local.value.account, action.job)) {
                        // Discarding the job of an unknown install outcome settles that job only; the backup is verified again.
                        local.update { it.copy(unknownInstalls = (it.unknownInstalls - action.job).toPersistentSet()) }
                        if (local.value.verified?.id == action.job) {
                            local.update {
                                it.copy(
                                    step = BackupStep.LIST,
                                    verified = null,
                                    confirmMerge = false,
                                    codeProblem = null
                                )
                            }
                        }
                    }
                }
            }
            is BackupAction.Export -> heldBackup(action.job)?.let { event(BackupEvent.SaveArchive(it.id, backupFileName(it))) }
            is BackupAction.Discard -> if (!busy()) {
                heldBackup(action.job)?.let { job ->
                    run {
                        backups.discard(job.id)
                        local.update { it.copy(problem = null, statusNote = uiText(R.string.backup_discarded)) }
                    }
                }
            }
            is BackupAction.Exported -> {
                val destination = action.destination ?: return
                if (heldBackup(action.job) == null) return
                run {
                    when (val saved = backups.export(action.job, destination)) {
                        is ClientResult.Ready -> local.update { it.copy(problem = null, statusNote = uiText(R.string.backup_saved)) }
                        is ClientResult.Failed -> local.update { it.copy(problem = saved.problem.backupMessage(), statusNote = null) }
                        is ClientResult.Unavailable -> local.update {
                            it.copy(problem = uiText(R.string.backup_unavailable), statusNote = null)
                        }
                    }
                }
            }
            is BackupAction.UnlockRestored -> if (local.value.restored?.installedAccount == action.account) {
                event(
                    BackupEvent.Unlock(action.account)
                )
            }
            is BackupAction.RecoverNetworking -> if (recoverable(action.account)) local.update { it.copy(confirmRecover = action.account) }
            BackupAction.ConfirmRecover -> {
                val account = local.value.confirmRecover ?: return
                local.update { it.copy(confirmRecover = null) }
                if (recoverable(account)) event(BackupEvent.Recover(account))
            }
            BackupAction.DismissRecover -> local.update { it.copy(confirmRecover = null) }
            BackupAction.Finish -> local.update { it.copy(step = BackupStep.LIST, restored = null, confirmRecover = null) }
            BackupAction.Back -> when (local.value.step) {
                BackupStep.LIST -> {
                    discardImport()
                    event(BackupEvent.Back)
                }
                // The verified job stays in the list with Install and Cancel; leaving the step does not consume it. A job whose
                // install outcome is unknown stays unknown and followed: its row offers only Discard.
                BackupStep.INSTALL -> if (!busy()) {
                    local.update {
                        val unknown = it.verified != null && it.verified.id in it.unknownInstalls
                        it.copy(
                            step = BackupStep.LIST,
                            verified = null,
                            following = if (unknown) it.following else null,
                            confirmMerge = false,
                            codeProblem = null,
                            problem = null
                        )
                    }
                }
                // The job keeps running; the screen still follows it and opens the next step when it gets there.
                BackupStep.VERIFYING, BackupStep.INSTALLING -> if (!busy()) step(BackupStep.LIST)
                BackupStep.RESTORED -> local.update { it.copy(step = BackupStep.LIST, restored = null, confirmRecover = null) }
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
            // After a relaunch the jobs of unknown install outcomes are still never installed again, and still followed and
            // polled even while the first list read fails.
            val unknown = backups.unknownInstalls()
            if (unknown.isNotEmpty()) {
                local.update {
                    it.copy(
                        unknownInstalls = (it.unknownInstalls + unknown).toPersistentSet(),
                        following = it.following ?: unknown.first()
                    )
                }
            }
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
        if (!local.value.ready || jobsDenied || watch?.isActive == true) return
        val account = local.value.account
        watch = viewModelScope.launch {
            backups.changes(account).collect { change ->
                if (jobsDenied) return@collect
                if (change is ClientResult.Ready) {
                    reload()
                } else if (change is ClientResult.Failed) local.update { it.copy(problem = change.problem.backupMessage()) }
            }
        }
        pollWhileRunning()
    }

    private var poll: Job? = null

    /**
     * Rereads the list every [JOB_POLL_MS] while a job runs, or an install outcome is unknown, and the stream is followed;
     * stops once all have ended and the unknown outcome is settled.
     */
    private fun pollWhileRunning() {
        if (poll?.isActive == true || watch?.isActive != true || !pollNeeded()) return
        poll = viewModelScope.launch {
            while (watch?.isActive == true && pollNeeded()) {
                delay(JOB_POLL_MS)
                if (watch?.isActive == true) reload()
            }
        }
    }

    private fun pollNeeded() = !jobsDenied && (local.value.unknownInstalls.isNotEmpty() || local.value.jobs.any { it.state.running })

    private suspend fun reload() {
        if (jobsDenied) return
        local.update { it.copy(loading = true) }
        when (val rows = backups.jobs(local.value.account)) {
            is ClientResult.Ready -> {
                jobsDenied = false
                // A restore archive copy is removed as soon as its job ends.
                rows.value.filter { it.kind == BackupJobKind.RESTORE && it.state.terminal }.forEach { backups.discard(it.id) }
                rows.value.filter {
                    it.kind == BackupJobKind.BACKUP && it.state.terminal && it.state != BackupJobState.DONE
                }.forEach { backups.discard(it.id) }
                // Each unknown install outcome is settled on its own, once this read shows that job moved on.
                val settled = rows.value.filter { it.state.settlesUnknownInstall }.map { it.id }.toSet()
                local.update {
                    it.copy(
                        loading = false,
                        jobs = rows.value.toPersistentList(),
                        unknownInstalls = (it.unknownInstalls - settled).toPersistentSet()
                    )
                }
                follow(rows.value)
                pollWhileRunning()
                refreshRecoverable(rows.value)
            }
            // While an install outcome is unknown, that stays the message: an unreadable list does not answer it.
            is ClientResult.Failed -> {
                if (rows.problem.statusName == BACKUP_CAPABILITY_DENIED || rows.problem.check == "capability_denied") {
                    jobsDenied = true
                    watch?.cancel()
                    watch = null
                    poll?.cancel()
                }
                local.update {
                    it.copy(loading = false, problem = if (it.unknownInstalls.isNotEmpty()) it.problem else rows.problem.backupMessage())
                }
            }
            is ClientResult.Unavailable -> local.update {
                it.copy(
                    loading = false,
                    problem = if (it.unknownInstalls.isNotEmpty()) it.problem else uiText(R.string.backup_unavailable)
                )
            }
        }
    }

    /**
     * Rereads `account.status` for each finished new-account restore whose networking is pending: only an account this
     * device is not authorized for (`local_device_authorized == false`) is offered networking recovery from the list.
     */
    private suspend fun refreshRecoverable(rows: List<BackupJob>) {
        val candidates = rows.filter(::pendingNewAccount).mapNotNull { it.installedAccount }.distinct()
        val recoverable = candidates.filter { account ->
            (accounts.localDeviceAuthorized(account) as? ClientResult.Ready)?.value == false
        }.toPersistentSet()
        if (recoverable != local.value.recoverable) local.update { it.copy(recoverable = recoverable) }
    }

    /**
     * Moves the followed restore job's screen along with its SDK state: verified opens install (also when the person went
     * back to the list meanwhile), installing and done move on (also from the install step, after a lost install reply),
     * a failure returns to the list with its typed message. A job whose install outcome is unknown never reopens install
     * from a verified read: the reply may still be on its way (glossary rule 7).
     */
    private fun follow(rows: List<BackupJob>) {
        val id = local.value.following ?: return
        val job = rows.firstOrNull { it.id == id } ?: return
        val step = local.value.step
        when (job.state) {
            BackupJobState.VERIFIED -> {
                if (job.archive == null || job.kind != BackupJobKind.RESTORE) return
                // Still verified after an unknown outcome proves nothing: the install may yet be admitted. Wait or discard.
                if (job.id in local.value.unknownInstalls) {
                    if (step == BackupStep.INSTALL) local.update { it.copy(verified = job) }
                    return
                }
                // Once install was admitted, or on the install steps, a verified row is a stale read or a refused admission.
                val waiting = step == BackupStep.VERIFYING || (step == BackupStep.LIST && !admitted)
                if (!waiting) return
                local.update { it.copy(step = BackupStep.INSTALL, verified = job, following = null, confirmMerge = false) }
            }
            BackupJobState.INSTALLING -> if (step == BackupStep.INSTALL) {
                admitted = true
                local.update {
                    it.copy(step = BackupStep.INSTALLING, confirmMerge = false, codeProblem = null, problem = null)
                }
            }
            BackupJobState.DONE -> local.update {
                if (step == BackupStep.INSTALLING || step == BackupStep.LIST || step == BackupStep.INSTALL) {
                    it.copy(
                        step = BackupStep.RESTORED,
                        restored = job,
                        verified = null,
                        following = null,
                        codeProblem = null,
                        problem = null
                    )
                } else {
                    it.copy(following = null)
                }
            }
            BackupJobState.FAILED -> local.update {
                it.copy(
                    step = if (step in FOLLOWING_STEPS) BackupStep.LIST else step,
                    verified = null,
                    following = null,
                    codeProblem = null,
                    problem = uiText(backupFailure(job.failure))
                )
            }
            BackupJobState.CANCELLED -> local.update {
                it.copy(
                    step = if (step in FOLLOWING_STEPS) BackupStep.LIST else step,
                    verified = null,
                    following = null,
                    codeProblem = null
                )
            }
            else -> Unit
        }
    }

    /**
     * The install reply is the admitted job (`installing`), followed until `done`. A preflight refusal such as
     * `restore_setup_required` leaves the verified job as it was: the install step stays open for a corrected retry, with
     * the refusal at the code fields. A lost reply is not permission to install again (glossary rule 7): that job is never
     * installed again; it is followed until the list reads it installing, done or failed, or the person discards it.
     */
    private fun installed(result: ClientResult<BackupJob>) {
        when (result) {
            is ClientResult.Ready -> {
                admitted = true
                local.update {
                    it.copy(
                        step = BackupStep.INSTALLING,
                        following = result.value.id,
                        confirmMerge = false,
                        codeProblem = null,
                        problem = null
                    )
                }
                follow(listOf(result.value))
            }
            is ClientResult.Failed -> if (result.problem.outcome == ClientOutcome.UNKNOWN ||
                result.problem.statusName == INSTALL_OUTCOME_UNKNOWN
            ) {
                lostInstallReply()
            } else {
                val message = result.problem.backupMessage()
                val atCode = result.problem.statusName in CODE_REFUSALS
                // Still followed: a job the refusal ended (expired staging, for example) returns to the list with its reason.
                local.update {
                    it.copy(
                        following = it.verified?.id,
                        codeProblem = if (atCode) message else null,
                        problem = if (atCode) null else message
                    )
                }
            }
            is ClientResult.Unavailable -> lostInstallReply()
        }
    }

    /** The verified job joins the unknown set; the jobs already in it stay (one unknown outcome never frees another). */
    private fun lostInstallReply() = local.update {
        it.copy(
            following = it.verified?.id ?: it.following,
            unknownInstalls = it.verified?.id?.let { job -> (it.unknownInstalls + job).toPersistentSet() } ?: it.unknownInstalls,
            confirmMerge = false,
            codeProblem = null,
            // The install step and the job row say it (glossary rule 7); no second banner.
            problem = null
        )
    }

    /** The current list still shows [job] verified; otherwise the job is followed to wherever the list says it is. */
    private fun stillVerified(job: String): Boolean {
        val row = local.value.jobs.firstOrNull { it.id == job }
        if (row != null && row.kind == BackupJobKind.RESTORE && row.state == BackupJobState.VERIFIED && row.archive != null) return true
        local.update {
            it.copy(following = job, problem = if (row == null) uiText(R.string.backup_failure_job_gone) else it.problem)
        }
        if (row != null) follow(local.value.jobs) else viewModelScope.launch { reload() }
        return false
    }

    /**
     * Networking recovery is offered for the new-account restore just finished on this screen, and from the list for a
     * finished new-account restore whose networking is pending and whose device is not authorized (see [refreshRecoverable]).
     * A merge restore never offers it.
     */
    private fun recoverable(account: String): Boolean {
        val restored = local.value.restored
        if (local.value.step == BackupStep.RESTORED && restored != null && restored.installedAccount == account &&
            restored.archive?.merge == false
        ) {
            return true
        }
        return account in local.value.recoverable &&
            local.value.jobs.any { pendingNewAccount(it) && it.installedAccount == account }
    }

    private fun heldBackup(job: String): BackupJob? = local.value.jobs.firstOrNull {
        it.id == job && it.kind == BackupJobKind.BACKUP && it.state == BackupJobState.DONE && it.archiveHeld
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
            local.update { it.copy(working = true, problem = null, statusNote = null) }
            try {
                block()
                reload()
            } finally {
                local.update { it.copy(working = false) }
            }
        }
    }
    private fun busy() = work?.isActive == true
    private fun step(step: BackupStep) = local.update { it.copy(step = step, problem = null, statusNote = null) }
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

/** Install refusals about the new account code, shown at the code fields rather than at the top of the page. */
private val CODE_REFUSALS = setOf(RESTORE_SETUP_REQUIRED, "not_six_digits", "trivial_code")

/** A finished new-account restore whose installed account's networking is still pending. */
fun pendingNewAccount(job: BackupJob): Boolean = job.kind == BackupJobKind.RESTORE && job.state == BackupJobState.DONE &&
    job.networkingPending && job.archive?.merge == false && job.installedAccount != null

/** The name a finished backup is saved under and listed as. */
fun backupFileName(job: BackupJob): String = "ramflux-backup-" + job.createdAt + ".rfbackup"

/** The localized name of an SDK progress phase (`BackupCategory`), or null for one this app does not know. */
@androidx.annotation.StringRes
fun backupPhase(category: String): Int? = when (category) {
    "identity" -> R.string.backup_phase_identity
    "contacts" -> R.string.backup_phase_contacts
    "conversations" -> R.string.backup_phase_conversations
    "messages" -> R.string.backup_phase_messages
    "groups" -> R.string.backup_phase_groups
    "surfaces" -> R.string.backup_phase_surfaces
    "tasks" -> R.string.backup_phase_tasks
    "settings" -> R.string.backup_phase_settings
    "attachments" -> R.string.backup_phase_attachments
    else -> null
}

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
    UNKNOWN_INSTALLS_FULL -> R.string.backup_unknown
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
