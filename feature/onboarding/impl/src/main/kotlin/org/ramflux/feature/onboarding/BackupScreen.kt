// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.ramflux.data.AccountCode
import org.ramflux.data.ArchivePassphrase
import org.ramflux.data.BackupJob
import org.ramflux.data.BackupJobKind
import org.ramflux.data.BackupJobState
import org.ramflux.data.BackupRepository
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.*
import org.ramflux.feature.onboarding.impl.R

/**
 * Host owns navigation; archives move through the Storage Access Framework only (create and open document). [onUnlock] opens a
 * restored account with its new code; [onRecover] starts phrase recovery of a restored account (`account.recover.begin`).
 */
@Composable
fun BackupNavigation(
    freshInstall: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onUnlock: (String) -> Unit = {},
    onRecover: (String) -> Unit = {},
    vm: BackupViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val unlock by rememberUpdatedState(onUnlock)
    val recover by rememberUpdatedState(onRecover)
    var saving by remember { mutableStateOf<String?>(null) }
    // A pick or a save location that comes back into a locked account is refused, as a cancelled picker is.
    val pick = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
        rememberAppLockCheckedResult(
            onRefused = { vm.onAction(BackupAction.Picked(null)) }
        ) { uri: Uri? -> vm.onAction(BackupAction.Picked(uri)) }
    )
    val exported = { uri: Uri? ->
        saving?.let { vm.onAction(BackupAction.Exported(it, uri)) }
        saving = null
    }
    val save = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
        rememberAppLockCheckedResult(onRefused = { exported(null) }, onResult = exported)
    )
    LaunchedEffect(freshInstall) { vm.onAction(BackupAction.Open(freshInstall)) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { vm.onAction(BackupAction.Visible(true)) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.onAction(BackupAction.Visible(false)) }
    BackHandler { vm.onAction(BackupAction.Back) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                // Archives have no registered type; providers report them as generic binary files.
                BackupEvent.PickArchive -> pick.launch(arrayOf("application/octet-stream"))
                is BackupEvent.SaveArchive -> {
                    saving = event.job
                    save.launch(event.suggestedName)
                }
                BackupEvent.Back -> back()
                is BackupEvent.Unlock -> unlock(event.account)
                is BackupEvent.Recover -> recover(event.account)
            }
        }
    }
    BackupScreen(state, vm::onAction, modifier)
}

@Composable
fun BackupScreen(state: BackupState, onAction: (BackupAction) -> Unit, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val passphrase = remember { ErasableBuffer() }
    val repeat = remember { ErasableBuffer() }
    val code = remember { ErasableBuffer() }
    val codeRepeat = remember { ErasableBuffer() }
    var filled by remember { mutableIntStateOf(0) }
    var repeated by remember { mutableIntStateOf(0) }
    var confirmDiscardJobId by remember { mutableStateOf<String?>(null) }
    confirmDiscardJobId?.let { jobId ->
        KitConfirmDialog(
            title = stringResource(R.string.backup_discard_confirm_title),
            body = stringResource(R.string.backup_discard_confirm_body),
            confirm = stringResource(R.string.backup_discard),
            dismiss = stringResource(R.string.backup_cancel),
            onConfirm = {
                confirmDiscardJobId = null
                onAction(BackupAction.Discard(jobId))
            },
            onDismiss = { confirmDiscardJobId = null },
            tag = "backup-discard-dialog",
            destructive = true,
            busy = state.working
        )
    }
    Scaffold(modifier = modifier.testTag("backup-window"), contentWindowInsets = WindowInsets(0, 0, 0, 0)) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding()) {
            KitPageHeader(stringResource(if (state.freshInstall) R.string.backup_restore_title else R.string.backup_title), onBack = {
                onAction(BackupAction.Back)
            })
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = theme.gap.dp),
                contentPadding = PaddingValues(vertical = theme.gap.dp),
                verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                state.statusNote?.let { note ->
                    item("status-note") { KitTipBar(note.render(), "circle-check", tag = "backup-status-note") }
                }
                state.problem?.let { problem ->
                    item("problem") { StatusLine(problem.render(), tag = "backup-problem", announce = problem) }
                }
                when (state.step) {
                    BackupStep.LIST, BackupStep.PICKING -> {
                        item("actions") {
                            Column(verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                                if (!state.freshInstall) {
                                    KitButton(stringResource(R.string.backup_create), {
                                        onAction(BackupAction.StartCreate)
                                    }, enabled = state.ready && !state.working, tag = "backup-create")
                                }
                                KitButton(
                                    stringResource(R.string.backup_restore),
                                    { onAction(BackupAction.StartRestore) },
                                    kind = KitButtonKind.Secondary,
                                    enabled = state.ready && !state.working,
                                    tag = "backup-restore"
                                )
                                Text(stringResource(R.string.backup_storage_help), color = theme.secondary)
                            }
                        }
                        if (state.ready && !state.loading && state.jobs.isEmpty()) {
                            item("empty") { KitEmpty("database-backup", stringResource(R.string.backup_empty), "") }
                        }
                        items(state.jobs, key = { "job:" + it.id }, contentType = { "job" }) { job ->
                            JobRow(job, state, onAction) { confirmDiscardJobId = it }
                        }
                    }
                    BackupStep.CREATE -> item("create") {
                        Column(verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                            Text(stringResource(R.string.backup_passphrase_help))
                            ErasableSecretField(
                                passphrase,
                                stringResource(R.string.backup_passphrase),
                                "backup-passphrase",
                                !state.working,
                                true,
                                1024
                            ) {
                                // Unicode scalars, as the SDK counts them; never UTF-16 units.
                                filled = ArchivePassphrase.scalars(passphrase.owned())
                            }
                            ErasableSecretField(
                                repeat,
                                stringResource(R.string.backup_passphrase_repeat),
                                "backup-passphrase-repeat",
                                !state.working,
                                true,
                                1024
                            ) {
                                repeated = repeat.owned().size
                            }
                            KitButton(
                                stringResource(R.string.backup_create_confirm),
                                {
                                    onAction(BackupAction.SubmitCreate(passphrase, repeat))
                                    filled = 0
                                    repeated = 0
                                },
                                enabled = !state.working && filled >= BackupRepository.MIN_ARCHIVE_PASSPHRASE && repeated > 0,
                                tag = "backup-create-confirm"
                            )
                        }
                    }
                    BackupStep.IMPORTING -> item("working") { KitEmpty("loader-circle", stringResource(R.string.backup_working), "") }
                    BackupStep.VERIFYING, BackupStep.INSTALLING -> item("following") { Following(state, onAction) }
                    BackupStep.RESTORED -> state.restored?.let { job -> item("restored") { Restored(job, state, onAction) } }
                    BackupStep.RESTORE_PASSPHRASE -> item("verify") {
                        Column(verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                            Text(stringResource(R.string.backup_verify_help))
                            ErasableSecretField(
                                passphrase,
                                stringResource(R.string.backup_passphrase),
                                "restore-passphrase",
                                !state.working,
                                true,
                                1024
                            ) {
                                filled = passphrase.owned().size
                            }
                            KitButton(stringResource(R.string.backup_verify), {
                                onAction(BackupAction.SubmitVerify(passphrase))
                            }, enabled = !state.working && filled > 0, tag = "backup-verify")
                        }
                    }
                    BackupStep.INSTALL -> state.verified?.let { job -> item("install") { Install(job, state, code, codeRepeat, onAction) } }
                }
            }
        }
    }
}

@Composable
private fun Install(job: BackupJob, state: BackupState, code: ErasableBuffer, repeat: ErasableBuffer, onAction: (BackupAction) -> Unit) {
    val theme = LocalRFTheme.current
    val archive = job.archive ?: return
    Column(Modifier.testTag("backup-install"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        KitSummaryCard(archive.label ?: archive.account, stringResource(R.string.backup_archive_account))
        LtrCode(archive.account, tag = "backup-archive-account")
        archive.createdAt?.let { Text(stringResource(R.string.backup_archive_created, UiText.DateTime(it).render())) }
        // Facts from the authenticated preview: how it restores (merge or not) and what it holds.
        Column(Modifier.testTag("backup-preview-facts")) {
            Fact(
                stringResource(R.string.backup_restore_mode),
                stringResource(if (archive.merge) R.string.backup_mode_merge else R.string.backup_mode_new),
                "backup-restore-mode"
            )
            job.counts?.let { counts ->
                Text(stringResource(R.string.backup_archive_contents), color = theme.secondary)
                Fact(stringResource(R.string.backup_count_contacts), counts.contacts.toString(), "backup-count-contacts")
                Fact(stringResource(R.string.backup_count_conversations), counts.conversations.toString(), "backup-count-conversations")
                Fact(stringResource(R.string.backup_count_messages), counts.messages.toString(), "backup-count-messages")
                Fact(stringResource(R.string.backup_count_groups), counts.groups.toString(), "backup-count-groups")
                Fact(stringResource(R.string.backup_count_attachments), counts.attachments.toString(), "backup-count-attachments")
            }
        }
        if (job.id in state.unknownInstalls) {
            UnknownInstall(job, state, onAction)
            return@Column
        }
        if (archive.merge) {
            Text(stringResource(R.string.backup_merge_help))
            if (state.confirmMerge) {
                KitSecurityWarning(
                    stringResource(R.string.backup_merge_confirm_title),
                    stringResource(R.string.backup_merge_confirm_body),
                    KitWarningTone.Warning
                )
                KitButton(stringResource(R.string.backup_merge_confirm), {
                    onAction(BackupAction.ConfirmMerge)
                }, enabled = !state.working, tag = "backup-merge-confirm")
            } else {
                KitButton(
                    stringResource(R.string.backup_merge),
                    { onAction(BackupAction.Merge) },
                    enabled = !state.working,
                    tag = "backup-merge"
                )
            }
        } else {
            Text(stringResource(R.string.backup_new_account_help))
            NewAccountCode(state, code, repeat, onAction)
        }
        KitButton(
            stringResource(R.string.backup_cancel),
            { onAction(BackupAction.Cancel(job.id)) },
            kind = KitButtonKind.Secondary,
            enabled = !state.working,
            tag = "backup-install-cancel"
        )
    }
}

/**
 * Glossary rule 7: the install outcome of this job is unknown, so it is never installed again. The person waits while the
 * job list is reread, or discards the job (cancel) and verifies the backup again.
 */
@Composable
private fun UnknownInstall(job: BackupJob, state: BackupState, onAction: (BackupAction) -> Unit) {
    val theme = LocalRFTheme.current
    Column(Modifier.testTag("backup-install-unknown"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        KitTipBar(stringResource(R.string.backup_install_unknown), "info", tag = "backup-install-unknown-note")
        KitButton(
            stringResource(R.string.backup_install_wait),
            { onAction(BackupAction.Back) },
            enabled = !state.working,
            tag = "backup-install-wait"
        )
        KitButton(
            stringResource(R.string.backup_install_discard_check),
            { onAction(BackupAction.Cancel(job.id)) },
            kind = KitButtonKind.Secondary,
            enabled = !state.working,
            tag = "backup-install-discard"
        )
    }
}

/**
 * The new account code, entered twice. The action stays disabled until both entries match and pass the six-digit rules; the
 * rule refusal shows under the first field and the mismatch under the second, never both. A refusal from the SDK
 * (`restore_setup_required`) shows at the first field until a new code is typed.
 */
@Composable
private fun NewAccountCode(state: BackupState, code: ErasableBuffer, repeat: ErasableBuffer, onAction: (BackupAction) -> Unit) {
    val theme = LocalRFTheme.current
    var digits by remember { mutableIntStateOf(0) }
    var repeated by remember { mutableIntStateOf(0) }
    var trivial by remember { mutableStateOf(false) }
    var same by remember { mutableStateOf(false) }
    fun compare() {
        val first = code.owned()
        val second = repeat.owned()
        digits = first.size
        repeated = second.size
        trivial = first.size == AccountCode.DIGITS && AccountCode.newCodeRefusal(first) != null
        same = first.size == second.size && first.indices.fold(0) { diff, i -> diff or (first[i].code xor second[i].code) } == 0
    }
    val full = digits == AccountCode.DIGITS
    val firstError = when {
        full && trivial -> stringResource(R.string.backup_code_refused)
        digits == 0 && repeated == 0 -> state.codeProblem?.render()
        else -> null
    }
    val mismatch = full && !trivial && repeated == AccountCode.DIGITS && !same
    Column(Modifier.testTag("backup-new-code-form"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        AccountCodeField(
            code,
            stringResource(R.string.backup_new_code),
            "backup-new-code",
            !state.working,
            error = firstError
        ) { compare() }
        AccountCodeField(
            repeat,
            stringResource(R.string.backup_new_code_repeat),
            "backup-new-code-repeat",
            !state.working,
            error = if (mismatch) stringResource(R.string.backup_code_mismatch) else null
        ) { compare() }
        Text(stringResource(R.string.backup_code_help), color = theme.secondary, modifier = Modifier.testTag("backup-code-help"))
        KitButton(
            stringResource(R.string.backup_install_new),
            { onAction(BackupAction.InstallNew(code, repeat)) },
            enabled = !state.working && full && !trivial && repeated == AccountCode.DIGITS && same,
            tag = "backup-install-new"
        )
    }
}

@Composable
private fun Fact(label: String, value: String, tag: String) {
    KitRow(label, {}, value = value, trailing = KitRowTrailing.None, testTag = tag)
}

/** The followed restore job while it is checked or installed; checking can be cancelled, installing cannot. */
@Composable
private fun Following(state: BackupState, onAction: (BackupAction) -> Unit) {
    val theme = LocalRFTheme.current
    val job = state.jobs.firstOrNull { it.id == state.following }
    val installing = state.step == BackupStep.INSTALLING
    Column(Modifier.testTag("backup-following"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        KitEmpty("loader-circle", stringResource(if (installing) R.string.backup_installing_help else R.string.backup_verifying_help), "")
        job?.let { Text(progress(it), color = theme.secondary, modifier = Modifier.testTag("backup-following-progress")) }
        if (!installing && job != null && !job.state.terminal) {
            KitButton(
                stringResource(R.string.backup_cancel),
                { onAction(BackupAction.Cancel(job.id)) },
                kind = KitButtonKind.Secondary,
                enabled = !state.working,
                tag = "backup-following-cancel"
            )
        }
    }
}

/**
 * A finished restore: content is committed. A new-account restore stays closed until unlocked with the new code, and its
 * networking stays pending until the separate phrase recovery, which is confirmed first. A merge offers neither; a row
 * without its archive preview is not taken for a new account.
 */
@Composable
private fun Restored(job: BackupJob, state: BackupState, onAction: (BackupAction) -> Unit) {
    val theme = LocalRFTheme.current
    val account = job.installedAccount
    val fresh = job.archive?.merge == false
    Column(Modifier.testTag("backup-restored"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        Text(
            stringResource(R.string.backup_restored_title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.testTag("backup-restored-title")
        )
        if (fresh) {
            KitTipBar(stringResource(R.string.backup_restored_body), "info", tag = "backup-restored-networking")
        } else if (job.archive?.merge == true) {
            Text(stringResource(R.string.backup_restored_merged), Modifier.testTag("backup-restored-merged"))
        }
        account?.let { LtrCode(it, tag = "backup-restored-account") }
        if (account != null && fresh) {
            KitButton(
                stringResource(R.string.backup_unlock_restored),
                { onAction(BackupAction.UnlockRestored(account)) },
                tag = "backup-unlock-restored"
            )
            if (state.confirmRecover == account) {
                RecoverConfirm(state, "backup-recover", onAction)
            } else {
                Text(stringResource(R.string.backup_recover_networking_help), color = theme.secondary)
                KitButton(
                    stringResource(R.string.backup_recover_networking),
                    { onAction(BackupAction.RecoverNetworking(account)) },
                    kind = KitButtonKind.Secondary,
                    tag = "backup-recover-networking"
                )
            }
        }
        KitButton(
            stringResource(R.string.backup_done),
            { onAction(BackupAction.Finish) },
            kind = KitButtonKind.Secondary,
            tag = "backup-restored-done"
        )
    }
}

/** Networking recovery may sign out the account's other devices: it is said, and confirmed, before the ceremony starts. */
@Composable
private fun RecoverConfirm(state: BackupState, tag: String, onAction: (BackupAction) -> Unit) {
    val theme = LocalRFTheme.current
    Column(Modifier.testTag("$tag-confirm"), verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
        KitSecurityWarning(
            stringResource(R.string.backup_recover_confirm_title),
            stringResource(R.string.backup_recover_confirm_body),
            KitWarningTone.Warning
        )
        KitButton(
            stringResource(R.string.backup_recover_confirm),
            { onAction(BackupAction.ConfirmRecover) },
            enabled = !state.working,
            tag = "$tag-continue"
        )
        KitButton(
            stringResource(R.string.backup_cancel),
            { onAction(BackupAction.DismissRecover) },
            kind = KitButtonKind.Secondary,
            tag = "$tag-dismiss"
        )
    }
}

/** Percent and the localized phase name; a phase this app does not know is left out, never shown as the SDK's value. */
@Composable
private fun progress(job: BackupJob): String {
    val total = job.bytesTotal ?: job.itemsTotal
    val done = if (job.bytesTotal != null) job.bytesDone else job.itemsDone
    val phase = backupPhase(job.category)?.let { stringResource(it) }
    return if (total != null && total > 0) {
        val percent = (done * 100 / total).toInt().coerceIn(0, 100)
        if (phase != null) {
            stringResource(
                R.string.backup_progress,
                percent,
                phase
            )
        } else {
            stringResource(R.string.backup_progress_percent, percent)
        }
    } else {
        if (phase != null) stringResource(R.string.backup_progress_open, phase) else stringResource(R.string.backup_progress_open_plain)
    }
}

/**
 * One job: its name (the account in a restored backup, or when a backup was made), kind, state and start time, a typed reason
 * on failure, and its actions. A checked restore and a finished backup still in app storage can be discarded.
 */
@Composable
private fun JobRow(job: BackupJob, state: BackupState, onAction: (BackupAction) -> Unit, onRequestDiscard: (String) -> Unit) {
    val theme = LocalRFTheme.current
    val restore = job.kind == BackupJobKind.RESTORE
    val kind = stringResource(if (restore) R.string.backup_job_restore else R.string.backup_job_backup)
    val started = UiText.DateTime(job.createdAt).render()
    val name = if (restore) {
        job.archive?.let { it.label ?: it.account } ?: kind
    } else {
        stringResource(
            R.string.backup_job_backup_named,
            started
        )
    }
    val status = stringResource(
        when (job.state) {
            BackupJobState.PREPARING, BackupJobState.WRITING -> R.string.backup_state_writing
            BackupJobState.VERIFYING -> R.string.backup_state_verifying
            BackupJobState.VERIFIED -> R.string.backup_state_verified
            BackupJobState.INSTALLING -> R.string.backup_state_installing
            BackupJobState.DONE -> R.string.backup_state_done
            BackupJobState.FAILED -> R.string.backup_state_failed
            BackupJobState.CANCELLED -> R.string.backup_state_cancelled
        }
    )
    val restored = job.installedAccount
    Column(Modifier.fillMaxWidth().testTag("job:" + job.id), verticalArrangement = Arrangement.spacedBy((theme.gap / 2).dp)) {
        val detail = if (restore) {
            stringResource(R.string.backup_job_detail, stringResource(R.string.backup_job_detail, kind, status), started)
        } else {
            status
        }
        KitRow(name, {}, value = detail, trailing = KitRowTrailing.None, icon = "database-backup", divider = false, testTag = "job-title")
        Column(Modifier.padding(start = theme.gap.dp), verticalArrangement = Arrangement.spacedBy((theme.gap / 2).dp)) {
            JobDetails(job, state, restored, onAction, onRequestDiscard)
        }
        HorizontalDivider(color = theme.line)
    }
}

/** Progress, a typed failure, networking, the recovery confirmation and the actions of one job (in a column). */
@Composable
private fun JobDetails(
    job: BackupJob,
    state: BackupState,
    restored: String?,
    onAction: (BackupAction) -> Unit,
    onRequestDiscard: (String) -> Unit
) {
    val theme = LocalRFTheme.current
    val restore = job.kind == BackupJobKind.RESTORE
    if (job.state.running) Text(progress(job), color = theme.secondary, modifier = Modifier.testTag("job-progress"))
    // A typed, localized reason; the SDK's code itself is never shown.
    job.failure?.let { Text(stringResource(backupFailure(it)), Modifier.testTag("job-failure"), color = theme.danger) }
    if (pendingNewAccount(job)) {
        Text(
            stringResource(R.string.backup_restored_networking_pending),
            color = theme.secondary,
            modifier = Modifier.testTag("job-networking")
        )
    }
    val recover = restored != null && restored in state.recoverable && pendingNewAccount(job)
    if (recover && state.confirmRecover == restored) {
        RecoverConfirm(state, "job-recover", onAction)
    }
    // Glossary rule 7: a checked restore whose install outcome is unknown offers only Discard, then a new verify.
    val unknown = restore && job.id in state.unknownInstalls && job.state == BackupJobState.VERIFIED
    if (unknown) {
        Text(
            stringResource(R.string.backup_install_unknown),
            color = theme.secondary,
            modifier = Modifier.testTag("job-install-unknown")
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(theme.gap.dp), verticalAlignment = Alignment.CenterVertically) {
        val checked = restore && job.state == BackupJobState.VERIFIED && job.archive != null && !unknown
        if (!job.state.terminal && job.state != BackupJobState.INSTALLING) {
            // Cancelling a checked restore discards it (its staging and the private copy); a running job is cancelled.
            KitButton(
                stringResource(
                    when {
                        unknown -> R.string.backup_install_discard_check
                        checked -> R.string.backup_discard
                        else -> R.string.backup_cancel
                    }
                ),
                {
                    onAction(BackupAction.Cancel(job.id))
                },
                Modifier.weight(1f),
                kind = KitButtonKind.Secondary,
                size = KitButtonSize.Compact,
                enabled = !state.working,
                tag = if (checked || unknown) "job-discard" else "job-cancel"
            )
        }
        if (checked) {
            KitButton(
                stringResource(R.string.backup_install),
                { onAction(BackupAction.Install(job.id)) },
                modifier = Modifier.weight(1f),
                size = KitButtonSize.Compact,
                enabled = !state.working,
                tag = "job-install"
            )
        }
        if (recover && state.confirmRecover != restored) {
            KitButton(
                stringResource(R.string.backup_recover_networking),
                { onAction(BackupAction.RecoverNetworking(restored)) },
                kind = KitButtonKind.Secondary,
                modifier = Modifier.weight(1f),
                size = KitButtonSize.Compact,
                tag = "job-recover"
            )
        }
        if (job.kind == BackupJobKind.BACKUP && job.state == BackupJobState.DONE && job.archiveHeld) {
            KitButton(
                stringResource(R.string.backup_discard),
                { onRequestDiscard(job.id) },
                modifier = Modifier.weight(1f),
                kind = KitButtonKind.Secondary,
                size = KitButtonSize.Compact,
                enabled = !state.working,
                tag = "job-discard"
            )
            KitButton(
                stringResource(R.string.backup_save),
                { onAction(BackupAction.Export(job.id)) },
                modifier = Modifier.weight(1f),
                size = KitButtonSize.Compact,
                enabled = !state.working,
                tag = "job-save"
            )
        }
    }
}
