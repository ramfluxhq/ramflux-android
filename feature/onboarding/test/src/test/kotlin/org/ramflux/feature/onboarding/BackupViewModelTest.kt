// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.net.Uri
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.ramflux.data.*
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) = Dispatchers.setMain(StandardTestDispatcher())
        override fun finished(description: Description) = Dispatchers.resetMain()
    }

    private class Backups : BackupRepository {
        val calls = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        val changes = MutableSharedFlow<ClientResult<Unit>>()
        var listed = listOf<BackupJob>()
        var importResult: ClientResult<String> = ClientResult.Ready("/private/backups/in.rfbackup")

        /** The verified job the list reports once checking ends; verify itself answers with the job still `verifying`. */
        var verified: BackupJob? = null
        var secrets = mutableListOf<String>()
        var createResult: ClientResult<BackupJob>? = null
        val installResults = ArrayDeque<ClientResult<BackupJob>>()

        /** Runs inside install, as the SDK would move the job before a reply that may then be lost. */
        var onInstall: (() -> Unit)? = null
        var jobsUnavailable = false

        /** The repository's private unknown-install record, as [DefaultBackupRepository] keeps it (survives a new view model). */
        val marker = linkedSetOf<String>()
        override suspend fun unknownInstalls(): Set<String> = marker.toSet()
        override suspend fun jobs(account: String?): ClientResult<List<BackupJob>> {
            calls += "jobs:$account"
            if (jobsUnavailable) return ClientResult.Unavailable(ClientFeature.ONBOARDING)
            marker.removeAll(listed.filter { it.state.settlesUnknownInstall }.map { it.id }.toSet())
            return ClientResult.Ready(listed)
        }
        override fun changes(account: String?): Flow<ClientResult<Unit>> = changes.onStart { calls += "watch:$account" }
        override suspend fun create(account: String, passphrase: CharArray): ClientResult<BackupJob> {
            secrets += String(passphrase)
            passphrase.fill('\u0000')
            calls += "create:$account"
            return createResult ?: ClientResult.Ready(job("b1", BackupJobKind.BACKUP, BackupJobState.PREPARING))
        }
        override suspend fun export(job: String, destination: Uri) = ClientResult.Ready(Unit).also { calls += "export:$job" }
        override suspend fun import(source: Uri) = importResult.also { calls += "import" }
        override suspend fun verify(account: String?, archive: String, passphrase: CharArray): ClientResult<BackupJob> {
            secrets += String(passphrase)
            passphrase.fill('\u0000')
            calls += "verify:$account:$archive"
            // As the SDK does: the reply is the new job still verifying, without a preview.
            val id = requireNotNull(verified).id
            val checking = job(id, BackupJobKind.RESTORE, BackupJobState.VERIFYING)
            listed = listOf(checking) + listed.filter { it.id != id }
            return ClientResult.Ready(checking)
        }
        override suspend fun install(account: String?, job: String, newCode: CharArray?): ClientResult<BackupJob> {
            calls += "install:$account:$job:${newCode?.let(::String)}"
            newCode?.fill('\u0000')
            onInstall?.invoke()
            val result = installResults.removeFirstOrNull()
                ?: ClientResult.Ready(job(job, BackupJobKind.RESTORE, BackupJobState.INSTALLING))
            val unknown = result is ClientResult.Unavailable ||
                (result is ClientResult.Failed && result.problem.outcome == ClientOutcome.UNKNOWN)
            if (unknown) marker += job
            return result
        }
        override suspend fun cancel(account: String?, job: String): ClientResult<BackupJob> {
            calls += "cancel:$job"
            val cancelled = job(job, BackupJobKind.RESTORE, BackupJobState.CANCELLED)
            listed = listed.map { if (it.id == job) cancelled else it }
            marker -= job
            return ClientResult.Ready(cancelled)
        }

        /** The SDK finished checking: the list (and the stream) now carry the verified job with its preview. */
        suspend fun finishVerify() {
            val done = requireNotNull(verified)
            listed = listed.map { if (it.id == done.id) done else it }
            changes.emit(ClientResult.Ready(Unit))
        }
        override suspend fun discard(job: String) {
            discarded += job
        }
    }
    private class Accounts(private val active: String?, val authorized: Map<String, Boolean?> = emptyMap()) : AccountAccessRepository {
        val statusReads = mutableListOf<String>()
        override suspend fun localDeviceAuthorized(id: String): ClientResult<Boolean?> {
            statusReads += id
            return ClientResult.Ready(authorized[id])
        }
        override suspend fun list() = ClientResult.Ready(
            AccountCatalog(
                listOfNotNull(
                    active?.let {
                        AccountSummary(it, "Work", true, "unlocked")
                    }
                ),
                active
            )
        )
        override suspend fun select(id: String): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.ONBOARDING)
        override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.ONBOARDING)
    }
    companion object {
        fun job(
            id: String,
            kind: BackupJobKind,
            state: BackupJobState,
            archive: BackupArchive? = null,
            installed: String? = null,
            failure: String? = null,
            networking: String? = null,
            counts: BackupCounts? = null
        ) = BackupJob(
            id, kind, state, 1_700_000_000, null, "messages", 1, 4, 10, 100,
            archive, installed, failure, false, counts, networking
        )
        val COUNTS = BackupCounts(contacts = 3, conversations = 2, messages = 40, groups = 1, attachments = 5, attachmentBytes = 9_000)
    }
    private fun buffer(text: String) = ErasableBuffer().apply { replace(text.toCharArray()) }
    private fun installNew(code: String, repeat: String = code) = BackupAction.InstallNew(buffer(code), buffer(repeat))

    @Test fun settingsCreatesABackupFromAnErasableBufferAndSavesItThroughTheSystemPicker() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply { listed = listOf(job("done", BackupJobKind.BACKUP, BackupJobState.DONE).copy(archiveHeld = true)) }
        val vm = BackupViewModel(backups, Accounts("account"))
        val events = mutableListOf<BackupEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.toList(events) }
        vm.onAction(BackupAction.Open(false))
        runCurrent()
        assertEquals("account", vm.state.value.account)
        assertTrue("subscribes to the job stream on appear", "watch:account" in backups.calls)
        vm.onAction(BackupAction.StartCreate)
        val passphrase = buffer("a long archive passphrase")
        val repeat = buffer("a long archive passphrase")
        vm.onAction(BackupAction.SubmitCreate(passphrase, repeat))
        runCurrent()
        assertTrue(passphrase.isEmpty())
        assertTrue(repeat.isEmpty())
        assertEquals(listOf("a long archive passphrase"), backups.secrets)
        assertEquals(BackupStep.LIST, vm.state.value.step)
        vm.onAction(BackupAction.Export("done"))
        runCurrent()
        val save = events.filterIsInstance<BackupEvent.SaveArchive>().single()
        vm.onAction(BackupAction.Exported(save.job, Uri.parse("content://documents/1")))
        runCurrent()
        assertEquals("export:done", backups.calls.last { it.startsWith("export") })

        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertTrue(backups.calls.count { it.startsWith("jobs") } >= 3)
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
        assertEquals("unsubscribes on disappear", 0, backups.changes.subscriptionCount.value)
    }

    @Test fun aRunningJobIsRereadWithoutStreamEventsUntilItEnds() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply { listed = listOf(job("b1", BackupJobKind.BACKUP, BackupJobState.WRITING)) }
        val vm = BackupViewModel(backups, Accounts("account"))
        vm.onAction(BackupAction.Open(false))
        runCurrent()
        val before = backups.calls.count { it.startsWith("jobs") }
        // The job stream says nothing (daemon events do not reach the journal subscription); the list is polled.
        backups.listed = listOf(job("b1", BackupJobKind.BACKUP, BackupJobState.DONE))
        advanceTimeBy(2_500)
        runCurrent()
        assertTrue(backups.calls.count { it.startsWith("jobs") } > before)
        assertEquals(BackupJobState.DONE, vm.state.value.jobs.single().state)
        val settled = backups.calls.count { it.startsWith("jobs") }
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("no polling once every job ended", settled, backups.calls.count { it.startsWith("jobs") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    @Test fun freshInstallRestoresAsANewAccountAfterImportAndVerify() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply {
            verified = job("r1", BackupJobKind.RESTORE, BackupJobState.VERIFIED, BackupArchive("acct", "Lin", 1_700_000_000, merge = false))
        }
        val vm = BackupViewModel(backups, Accounts(null))
        val events = mutableListOf<BackupEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.toList(events) }
        vm.onAction(BackupAction.Open(true))
        runCurrent()
        assertNull(vm.state.value.account)
        vm.onAction(BackupAction.StartCreate)
        assertEquals("no backup without an account", BackupStep.LIST, vm.state.value.step)
        vm.onAction(BackupAction.StartRestore)
        runCurrent()
        assertEquals(BackupEvent.PickArchive, events.single())
        vm.onAction(BackupAction.Picked(Uri.parse("content://documents/archive")))
        runCurrent()
        assertEquals(BackupStep.RESTORE_PASSPHRASE, vm.state.value.step)
        vm.onAction(BackupAction.SubmitVerify(buffer("a long archive passphrase")))
        runCurrent()
        assertEquals("verify:null:/private/backups/in.rfbackup", backups.calls.first { it.startsWith("verify") })
        assertEquals("the reply is still verifying: the screen waits on that job", BackupStep.VERIFYING, vm.state.value.step)
        assertEquals("r1", vm.state.value.following)
        backups.finishVerify()
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        assertEquals("r1", vm.state.value.verified?.id)
        vm.onAction(BackupAction.Merge)
        assertFalse("a new account is never merged", vm.state.value.confirmMerge)
        val code = buffer("258036")
        val repeat = buffer("258036")
        vm.onAction(BackupAction.InstallNew(code, repeat))
        runCurrent()
        assertTrue(code.isEmpty() && repeat.isEmpty())
        assertEquals("install:null:r1:258036", backups.calls.first { it.startsWith("install") })
        assertEquals(BackupStep.INSTALLING, vm.state.value.step)
    }

    @Test fun mergeNeedsTheHostConfirmationAndLeavingDiscardsAnUnverifiedImport() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply {
            verified = job("r2", BackupJobKind.RESTORE, BackupJobState.VERIFIED, BackupArchive("account", null, null, merge = true))
        }
        val vm = BackupViewModel(backups, Accounts("account"))
        vm.onAction(BackupAction.Open(false))
        runCurrent()
        vm.onAction(BackupAction.Picked(Uri.parse("content://documents/archive")))
        runCurrent()
        vm.onAction(BackupAction.Back)
        runCurrent()
        assertEquals(listOf("/private/backups/in.rfbackup"), backups.discarded)
        assertEquals(BackupStep.LIST, vm.state.value.step)

        vm.onAction(BackupAction.Picked(Uri.parse("content://documents/archive")))
        runCurrent()
        vm.onAction(BackupAction.SubmitVerify(buffer("a long archive passphrase")))
        runCurrent()
        backups.finishVerify()
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        vm.onAction(BackupAction.ConfirmMerge)
        runCurrent()
        assertFalse(backups.calls.any { it.startsWith("install") })
        vm.onAction(BackupAction.Merge)
        vm.onAction(BackupAction.ConfirmMerge)
        runCurrent()
        assertEquals("install:account:r2:null", backups.calls.first { it.startsWith("install") })

        val tooLarge = ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = TOO_LARGE)
        backups.importResult = ClientResult.Failed(tooLarge)
        vm.onAction(BackupAction.Picked(Uri.parse("content://documents/huge")))
        runCurrent()
        assertEquals(BackupStep.LIST, vm.state.value.step)
        assertNotNull(vm.state.value.problem)
    }

    /** Opens the screen on a fresh install and drives import and verify up to the point the SDK reports the job verifying. */
    private fun TestScope.verifying(backups: Backups, vm: BackupViewModel) {
        vm.onAction(BackupAction.Open(true))
        runCurrent()
        vm.onAction(BackupAction.Picked(Uri.parse("content://documents/archive")))
        runCurrent()
        vm.onAction(BackupAction.SubmitVerify(buffer("a long archive passphrase")))
        runCurrent()
    }
    private fun refused(code: String) =
        ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = code))
    private fun newAccountArchive() = BackupArchive("acct", "Lin", 1_700_000_000, merge = false)

    // Rule 1: the verify reply is `verifying`; the list (polled without stream events) reports it verified later.
    @Test fun verifyFollowsTheJobThroughTheListUntilVerifiedWithoutStreamEvents() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply {
            verified = job("r1", BackupJobKind.RESTORE, BackupJobState.VERIFIED, newAccountArchive(), counts = COUNTS)
        }
        val vm = BackupViewModel(backups, Accounts(null))
        verifying(backups, vm)
        assertEquals(BackupStep.VERIFYING, vm.state.value.step)
        assertNull(vm.state.value.verified)
        advanceTimeBy(2_500)
        runCurrent()
        assertEquals(BackupStep.VERIFYING, vm.state.value.step)
        backups.listed = listOf(requireNotNull(backups.verified))
        advanceTimeBy(2_500)
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        // Rule 4: the preview carries the counts and merge=false as facts for the install step.
        assertEquals(COUNTS, vm.state.value.verified?.counts)
        assertEquals(false, vm.state.value.verified?.archive?.merge)
        assertNull(vm.state.value.following)
        val polls = backups.calls.count { it.startsWith("jobs") }
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("a verified job waits for the person: no polling", polls, backups.calls.count { it.startsWith("jobs") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Rule 1: a verified row in the list resumes the same job; leaving the install step keeps it.
    @Test fun aVerifiedRowInTheListResumesInstallOfTheSameJob() = runTest(timeout = 5.seconds) {
        val ready = job("r9", BackupJobKind.RESTORE, BackupJobState.VERIFIED, newAccountArchive())
        val backups = Backups().apply { listed = listOf(ready, job("old", BackupJobKind.RESTORE, BackupJobState.VERIFYING)) }
        val vm = BackupViewModel(backups, Accounts(null))
        vm.onAction(BackupAction.Open(true))
        runCurrent()
        vm.onAction(BackupAction.Install("old"))
        assertEquals("only a verified restore can be installed", BackupStep.LIST, vm.state.value.step)
        vm.onAction(BackupAction.Install("r9"))
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        vm.onAction(BackupAction.Back)
        runCurrent()
        assertEquals(BackupStep.LIST, vm.state.value.step)
        assertFalse("going back does not cancel the verified job", backups.calls.any { it.startsWith("cancel") })
        vm.onAction(BackupAction.Install("r9"))
        vm.onAction(installNew("258036"))
        runCurrent()
        assertEquals("install:null:r9:258036", backups.calls.single { it.startsWith("install") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Rules 2 and 3: restore_setup_required keeps the job and asks for the code again; done shows unlock and networking recovery.
    @Test fun installAsksForTheCodeAgainOnSetupRequiredThenReachesTheRestoredStep() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply { verified = job("r1", BackupJobKind.RESTORE, BackupJobState.VERIFIED, newAccountArchive()) }
        val vm = BackupViewModel(backups, Accounts(null))
        val events = mutableListOf<BackupEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.toList(events) }
        verifying(backups, vm)
        backups.finishVerify()
        runCurrent()
        backups.installResults += refused(RESTORE_SETUP_REQUIRED)
        val first = buffer("258036")
        vm.onAction(BackupAction.InstallNew(first, buffer("258036")))
        runCurrent()
        assertTrue(first.isEmpty())
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        assertEquals("r1", vm.state.value.verified?.id)
        assertEquals("the refusal is shown at the code fields", uiText(R.string.backup_restore_setup_required), vm.state.value.codeProblem)
        assertNull(vm.state.value.problem)
        vm.onAction(installNew("481937"))
        runCurrent()
        assertEquals(listOf("install:null:r1:258036", "install:null:r1:481937"), backups.calls.filter { it.startsWith("install") })
        assertEquals(BackupStep.INSTALLING, vm.state.value.step)
        assertEquals("r1", vm.state.value.following)
        assertNull(vm.state.value.codeProblem)

        val done =
            job(
                "r1",
                BackupJobKind.RESTORE,
                BackupJobState.DONE,
                newAccountArchive(),
                installed = "acct",
                networking = "networking_pending"
            )
        backups.listed = listOf(done)
        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(BackupStep.RESTORED, vm.state.value.step)
        val restored = requireNotNull(vm.state.value.restored)
        assertTrue("networking_pending is a successful content result", restored.networkingPending)
        assertEquals("acct", restored.installedAccount)
        vm.onAction(BackupAction.UnlockRestored("other"))
        vm.onAction(BackupAction.UnlockRestored("acct"))
        // Recovery may sign out other devices: it is confirmed before the ceremony starts.
        vm.onAction(BackupAction.RecoverNetworking("acct"))
        runCurrent()
        assertEquals("acct", vm.state.value.confirmRecover)
        assertEquals(listOf(BackupEvent.Unlock("acct")), events)
        vm.onAction(BackupAction.DismissRecover)
        runCurrent()
        assertNull(vm.state.value.confirmRecover)
        assertEquals(listOf(BackupEvent.Unlock("acct")), events)
        vm.onAction(BackupAction.RecoverNetworking("acct"))
        vm.onAction(BackupAction.ConfirmRecover)
        runCurrent()
        assertEquals(listOf(BackupEvent.Unlock("acct"), BackupEvent.Recover("acct")), events)
        vm.onAction(BackupAction.Finish)
        assertEquals(BackupStep.LIST, vm.state.value.step)
        // From the list, only an account account.status does not authorize on this device is offered recovery (none here).
        vm.onAction(BackupAction.RecoverNetworking("acct"))
        vm.onAction(BackupAction.RecoverNetworking("stranger"))
        runCurrent()
        assertNull(vm.state.value.confirmRecover)
        assertEquals(2, events.size)
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Rule 5: a failed job ends the followed step with a typed, localized message.
    @Test fun aFailedVerifyReturnsToTheListWithItsTypedMessage() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply { verified = job("r1", BackupJobKind.RESTORE, BackupJobState.VERIFIED, newAccountArchive()) }
        val vm = BackupViewModel(backups, Accounts(null))
        verifying(backups, vm)
        backups.listed = listOf(job("r1", BackupJobKind.RESTORE, BackupJobState.FAILED, failure = "wrong_passphrase"))
        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(BackupStep.LIST, vm.state.value.step)
        assertNull(vm.state.value.following)
        assertEquals(uiText(R.string.backup_wrong_passphrase), vm.state.value.problem)
        assertEquals(R.string.backup_failure_expired, backupFailure("staging_expired"))
        assertEquals(R.string.backup_failure_damaged, backupFailure("tampered"))
        assertEquals(R.string.backup_failure_space, backupFailure("insufficient_space"))
        assertEquals(R.string.backup_failed, backupFailure("some_future_code"))
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Rule 6: the list is reread in the foreground; cancel works while checking and on the install step.
    @Test fun foregroundRereadsTheListAndCancelWorksBeforeInstall() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply { verified = job("r1", BackupJobKind.RESTORE, BackupJobState.VERIFIED, newAccountArchive()) }
        val vm = BackupViewModel(backups, Accounts(null))
        verifying(backups, vm)
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
        val before = backups.calls.count { it.startsWith("jobs") }
        vm.onAction(BackupAction.Visible(true))
        runCurrent()
        assertTrue("foreground rereads the job list", backups.calls.count { it.startsWith("jobs") } > before)
        vm.onAction(BackupAction.Cancel("r1"))
        runCurrent()
        assertEquals("cancel:r1", backups.calls.last { it.startsWith("cancel") })
        assertEquals(BackupStep.LIST, vm.state.value.step)
        assertNull(vm.state.value.problem)

        backups.verified = job("r2", BackupJobKind.RESTORE, BackupJobState.VERIFIED, newAccountArchive())
        vm.onAction(BackupAction.Picked(Uri.parse("content://documents/archive")))
        runCurrent()
        vm.onAction(BackupAction.SubmitVerify(buffer("a long archive passphrase")))
        runCurrent()
        backups.finishVerify()
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        vm.onAction(BackupAction.Cancel("r2"))
        runCurrent()
        assertEquals("cancel:r2", backups.calls.last { it.startsWith("cancel") })
        assertEquals(BackupStep.LIST, vm.state.value.step)
        assertNull(vm.state.value.verified)
        assertFalse(backups.calls.any { it.startsWith("install") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Rule 7: entered twice, at least 15 Unicode scalars (not UTF-16 units); the SDK blocklist maps to a typed message.
    @Test fun createNeedsTwoMatchingEntriesOfFifteenScalarsAndMapsTheBlocklist() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts("account"))
        vm.onAction(BackupAction.Open(false))
        runCurrent()
        vm.onAction(BackupAction.StartCreate)
        val first = buffer("a long archive passphrase")
        val second = buffer("a long archive passphrasf")
        vm.onAction(BackupAction.SubmitCreate(first, second))
        runCurrent()
        assertTrue(first.isEmpty() && second.isEmpty())
        assertEquals(uiText(R.string.backup_passphrase_mismatch), vm.state.value.problem)
        assertFalse(backups.calls.any { it.startsWith("create") })

        // Fourteen emoji: 28 UTF-16 units but 14 scalars, one short.
        val emoji = "\uD83D\uDE00".repeat(14)
        assertEquals(28, emoji.length)
        assertEquals(14, ArchivePassphrase.scalars(emoji.toCharArray()))
        vm.onAction(BackupAction.SubmitCreate(buffer(emoji), buffer(emoji)))
        runCurrent()
        assertEquals(uiText(R.string.backup_passphrase_too_short), vm.state.value.problem)
        assertFalse(backups.calls.any { it.startsWith("create") })

        backups.createResult = refused(PASSPHRASE_TOO_COMMON)
        vm.onAction(BackupAction.SubmitCreate(buffer("films+pic+galeries"), buffer("films+pic+galeries")))
        runCurrent()
        assertEquals("create:account", backups.calls.single { it.startsWith("create") })
        assertEquals(uiText(R.string.backup_passphrase_too_common), vm.state.value.problem)
        assertEquals(BackupStep.CREATE, vm.state.value.step)
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    /** Drives a fresh install up to the install step of a verified job [id] with [archive]. */
    private suspend fun TestScope.atInstall(
        backups: Backups,
        vm: BackupViewModel,
        id: String = "r1",
        archive: BackupArchive = newAccountArchive()
    ) {
        backups.verified = job(id, BackupJobKind.RESTORE, BackupJobState.VERIFIED, archive)
        verifying(backups, vm)
        backups.finishVerify()
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
    }

    // Glossary rule 1: the new account code is entered twice; a mismatch installs nothing and wipes both entries.
    @Test fun aMismatchedRepeatOfTheNewCodeInstallsNothing() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm)
        val code = buffer("258036")
        val repeat = buffer("258037")
        vm.onAction(BackupAction.InstallNew(code, repeat))
        runCurrent()
        assertTrue(code.isEmpty() && repeat.isEmpty())
        assertFalse(backups.calls.any { it.startsWith("install") })
        assertEquals(uiText(R.string.backup_code_mismatch), vm.state.value.codeProblem)
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        vm.onAction(installNew("258036"))
        runCurrent()
        assertEquals("install:null:r1:258036", backups.calls.single { it.startsWith("install") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Audit follow-up 4 (M1): a restore row past verified is refused by Install even though it carries its archive.
    @Test fun installIsRefusedForARestoreRowThatIsNotVerifiedEvenWithItsArchive() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply {
            listed = listOf(
                job("installing", BackupJobKind.RESTORE, BackupJobState.INSTALLING, newAccountArchive()),
                job("done", BackupJobKind.RESTORE, BackupJobState.DONE, newAccountArchive(), installed = "acct"),
                job("failed", BackupJobKind.RESTORE, BackupJobState.FAILED, newAccountArchive(), failure = "interrupted")
            )
        }
        val vm = BackupViewModel(backups, Accounts(null))
        vm.onAction(BackupAction.Open(true))
        runCurrent()
        for (id in listOf("installing", "done", "failed")) {
            vm.onAction(BackupAction.Install(id))
            assertEquals(id, BackupStep.LIST, vm.state.value.step)
            assertNull(id, vm.state.value.verified)
        }
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Audit follow-up 4 (M8): a code entered on a merge archive never installs.
    @Test fun aCodeEnteredOnAMergeArchiveMakesNoInstall() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm, "r2", BackupArchive("account", null, null, merge = true))
        val code = buffer("258036")
        val repeat = buffer("258036")
        vm.onAction(BackupAction.InstallNew(code, repeat))
        runCurrent()
        assertTrue(code.isEmpty() && repeat.isEmpty())
        assertFalse(backups.calls.any { it.startsWith("install") })
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Audit follow-up 1: a lost install reply keeps following the job; install stays closed until the list answers.
    @Test fun aLostInstallReplyKeepsFollowingTheJobAndNeverInstallsTwice() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm)
        backups.installResults += ClientResult.Unavailable(ClientFeature.ONBOARDING)
        backups.jobsUnavailable = true
        vm.onAction(installNew("258036"))
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        assertEquals(setOf("r1"), vm.state.value.unknownInstalls)
        assertEquals("r1", vm.state.value.following)
        vm.onAction(installNew("481937"))
        runCurrent()
        assertEquals("no second install while the first is unknown", 1, backups.calls.count { it.startsWith("install") })

        // The SDK had admitted it: the list now reads installing, then done.
        backups.jobsUnavailable = false
        backups.listed = listOf(job("r1", BackupJobKind.RESTORE, BackupJobState.INSTALLING, newAccountArchive()))
        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(BackupStep.INSTALLING, vm.state.value.step)
        assertTrue("the list read settled it", vm.state.value.unknownInstalls.isEmpty())
        assertTrue(backups.marker.isEmpty())
        backups.listed = listOf(
            job(
                "r1", BackupJobKind.RESTORE, BackupJobState.DONE, newAccountArchive(),
                installed = "acct",
                networking = "networking_pending"
            )
        )
        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(BackupStep.RESTORED, vm.state.value.step)
        assertEquals(1, backups.calls.count { it.startsWith("install") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Glossary rule 7 (replaces "retry if the list still shows checked"): a timeout whose list read still says verified
    // proves nothing; install stays closed, the job is followed by polling, and Wait or Discard are the only ways on.
    @Test fun anUnknownInstallOutcomeWithTheJobStillVerifiedNeverReopensInstall() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm)
        backups.installResults += ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 10, ClientOutcome.UNKNOWN))
        vm.onAction(installNew("258036"))
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        assertEquals("the list read after the reply says verified; still unknown", setOf("r1"), vm.state.value.unknownInstalls)
        vm.onAction(installNew("258036"))
        runCurrent()
        assertEquals(1, backups.calls.count { it.startsWith("install") })
        // A verified job waits for the person and is not otherwise polled; an unknown outcome is.
        val reads = backups.calls.count { it.startsWith("jobs") }
        advanceTimeBy(2_500)
        runCurrent()
        assertTrue(backups.calls.count { it.startsWith("jobs") } > reads)
        // The first request was admitted late: the poll finds it installing and the screen moves on.
        backups.listed = listOf(job("r1", BackupJobKind.RESTORE, BackupJobState.INSTALLING, newAccountArchive()))
        advanceTimeBy(2_500)
        runCurrent()
        assertEquals(BackupStep.INSTALLING, vm.state.value.step)
        assertTrue(vm.state.value.unknownInstalls.isEmpty())
        assertEquals(1, backups.calls.count { it.startsWith("install") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Audit round 2 probe P1: lost reply with the list unreadable, Back, Install from the stale list row, a new code.
    @Test fun backAfterALostInstallReplyNeverReopensInstallFromAStaleListRow() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm)
        backups.installResults += ClientResult.Unavailable(ClientFeature.ONBOARDING)
        backups.jobsUnavailable = true
        vm.onAction(installNew("258036"))
        runCurrent()
        vm.onAction(BackupAction.Back)
        runCurrent()
        assertEquals(BackupStep.LIST, vm.state.value.step)
        assertEquals("kept across Back", setOf("r1"), vm.state.value.unknownInstalls)
        assertEquals("still followed", "r1", vm.state.value.following)
        vm.onAction(BackupAction.Install("r1"))
        runCurrent()
        assertEquals("the stale row does not reopen install", BackupStep.LIST, vm.state.value.step)
        val code = buffer("481937")
        vm.onAction(BackupAction.InstallNew(code, buffer("481937")))
        runCurrent()
        assertTrue(code.isEmpty())
        assertEquals(1, backups.calls.count { it.startsWith("install") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Glossary rule 7: list-row Install, a new code and a merge confirmation are all refused for the unknown job, also
    // after a relaunch (the record is the repository's); a verified read of it opens nothing.
    @Test fun theUnknownJobIsRefusedFromTheListANewCodeAMergeAndAfterARelaunch() = runTest(timeout = 5.seconds) {
        val merging = Backups()
        val merge = BackupViewModel(merging, Accounts(null))
        atInstall(merging, merge, "r2", BackupArchive("account", null, null, merge = true))
        merging.installResults += ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))
        merge.onAction(BackupAction.Merge)
        merge.onAction(BackupAction.ConfirmMerge)
        runCurrent()
        assertEquals(setOf("r2"), merge.state.value.unknownInstalls)
        merge.onAction(BackupAction.Merge)
        assertFalse("no second merge confirmation", merge.state.value.confirmMerge)
        merge.onAction(BackupAction.ConfirmMerge)
        merge.onAction(BackupAction.Back)
        merge.onAction(BackupAction.Install("r2"))
        merge.onAction(BackupAction.Merge)
        merge.onAction(BackupAction.ConfirmMerge)
        runCurrent()
        assertEquals(BackupStep.LIST, merge.state.value.step)
        assertEquals(1, merging.calls.count { it.startsWith("install") })
        merge.onAction(BackupAction.Visible(false))
        runCurrent()

        // Relaunch: a new view model over the same repository record. Its first list read fails, so only the relaunch read
        // of the record knows the job: it is refused, followed and polled before any list read succeeds.
        merging.jobsUnavailable = true
        val relaunched = BackupViewModel(merging, Accounts(null))
        relaunched.onAction(BackupAction.Open(true))
        runCurrent()
        assertEquals("known before any list read succeeds", setOf("r2"), relaunched.state.value.unknownInstalls)
        assertEquals("r2", relaunched.state.value.following)
        assertTrue("no list was read", relaunched.state.value.jobs.isEmpty())
        val failedReads = merging.calls.count { it.startsWith("jobs") }
        merging.jobsUnavailable = false
        advanceTimeBy(2_500)
        runCurrent()
        assertTrue("polling started although the first read failed", merging.calls.count { it.startsWith("jobs") } > failedReads)
        assertEquals("the list still reads it verified", BackupJobState.VERIFIED, relaunched.state.value.jobs.single().state)
        assertEquals(setOf("r2"), relaunched.state.value.unknownInstalls)
        assertEquals("a verified read opens nothing", BackupStep.LIST, relaunched.state.value.step)
        relaunched.onAction(BackupAction.Install("r2"))
        relaunched.onAction(BackupAction.Merge)
        relaunched.onAction(BackupAction.ConfirmMerge)
        relaunched.onAction(installNew("258036"))
        runCurrent()
        assertEquals(1, merging.calls.count { it.startsWith("install") })
        relaunched.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Glossary rule 7: Discard (cancel) is the way out; it clears the record, and the backup is verified again.
    @Test fun discardingTheUnknownJobClearsItsRecord() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm)
        backups.installResults += ClientResult.Unavailable(ClientFeature.ONBOARDING)
        vm.onAction(installNew("258036"))
        runCurrent()
        assertEquals(setOf("r1"), backups.marker)
        // The cancel reply itself settles the job: the list read after it fails here and is not needed.
        backups.jobsUnavailable = true
        vm.onAction(BackupAction.Cancel("r1"))
        runCurrent()
        assertTrue("cancel:r1" in backups.calls)
        assertTrue(backups.marker.isEmpty())
        assertTrue(vm.state.value.unknownInstalls.isEmpty())
        assertEquals(BackupStep.LIST, vm.state.value.step)
        backups.jobsUnavailable = false
        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertNull("the list reads it cancelled", vm.state.value.following)
        assertEquals(1, backups.calls.count { it.startsWith("install") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Audit follow-up 5: the current list is checked before a new-code install or a merge confirmation.
    @Test fun installAndMergeRecheckTheCurrentListRowFirst() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm)
        // Admitted from elsewhere meanwhile: the list moved on, the install step's snapshot did not.
        backups.listed = listOf(job("r1", BackupJobKind.RESTORE, BackupJobState.INSTALLING, newAccountArchive()))
        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        val code = buffer("258036")
        vm.onAction(BackupAction.InstallNew(code, buffer("258036")))
        runCurrent()
        assertTrue(code.isEmpty())
        assertFalse(backups.calls.any { it.startsWith("install") })
        assertEquals("the screen follows the job instead", BackupStep.INSTALLING, vm.state.value.step)

        val merging = Backups()
        val merge = BackupViewModel(merging, Accounts(null))
        atInstall(merging, merge, "r2", BackupArchive("account", null, null, merge = true))
        merging.listed = listOf(job("r2", BackupJobKind.RESTORE, BackupJobState.FAILED, failure = "staging_expired"))
        merging.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        merge.onAction(BackupAction.Merge)
        merge.onAction(BackupAction.ConfirmMerge)
        runCurrent()
        assertFalse(merging.calls.any { it.startsWith("install") })
        assertEquals(BackupStep.LIST, merge.state.value.step)
        assertEquals(uiText(R.string.backup_failure_expired), merge.state.value.problem)
        vm.onAction(BackupAction.Visible(false))
        merge.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Rule 3 and audit follow-up 2: from the list, recovery needs a new-account restore, networking pending and
    // account.status local_device_authorized == false; it is confirmed first. A merge never offers it.
    @Test fun listRecoveryIsGatedOnPendingNetworkingAndAnUnauthorizedDevice() = runTest(timeout = 5.seconds) {
        fun done(id: String, account: String, merge: Boolean = false, networking: String? = "networking_pending") = job(
            id,
            BackupJobKind.RESTORE,
            BackupJobState.DONE,
            BackupArchive(account, null, null, merge),
            installed = account,
            networking = networking
        )
        val backups = Backups().apply {
            listed = listOf(
                done("r1", "fresh"),
                done("r2", "authorized"),
                done("r3", "merged", merge = true),
                done("r4", "live", networking = "live"),
                done("r5", "unknown")
            )
        }
        val accounts = Accounts(
            "account",
            mapOf("fresh" to false, "authorized" to true, "merged" to false, "live" to false, "unknown" to null)
        )
        val vm = BackupViewModel(backups, accounts)
        val events = mutableListOf<BackupEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.toList(events) }
        vm.onAction(BackupAction.Open(false))
        runCurrent()
        assertEquals(setOf("fresh"), vm.state.value.recoverable)
        assertFalse("merge and live rows are not even asked", accounts.statusReads.any { it == "merged" || it == "live" })
        for (account in listOf("authorized", "merged", "live", "unknown", "stranger")) {
            vm.onAction(BackupAction.RecoverNetworking(account))
            assertNull(account, vm.state.value.confirmRecover)
        }
        vm.onAction(BackupAction.ConfirmRecover)
        runCurrent()
        assertTrue(events.isEmpty())
        vm.onAction(BackupAction.RecoverNetworking("fresh"))
        assertEquals("fresh", vm.state.value.confirmRecover)
        vm.onAction(BackupAction.ConfirmRecover)
        runCurrent()
        assertEquals(listOf(BackupEvent.Recover("fresh")), events)
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Audit follow-up 3 and rule 5: the done step of a merge restore, or of a row without its preview, offers no recovery.
    @Test fun theDoneStepOfAMergeOrOfARowWithoutItsArchiveOffersNoRecovery() = runTest(timeout = 5.seconds) {
        val merge = BackupArchive("account", null, null, merge = true)
        for (archive in listOf(merge, null)) {
            val backups = Backups()
            val vm = BackupViewModel(backups, Accounts(null, mapOf("account" to false)))
            atInstall(backups, vm, "r1", merge)
            vm.onAction(BackupAction.Merge)
            vm.onAction(BackupAction.ConfirmMerge)
            runCurrent()
            assertEquals(BackupStep.INSTALLING, vm.state.value.step)
            backups.listed = listOf(
                job("r1", BackupJobKind.RESTORE, BackupJobState.DONE, archive, installed = "account", networking = "networking_pending")
            )
            backups.changes.emit(ClientResult.Ready(Unit))
            runCurrent()
            assertEquals(BackupStep.RESTORED, vm.state.value.step)
            vm.onAction(BackupAction.RecoverNetworking("account"))
            assertNull(vm.state.value.confirmRecover)
            assertTrue(vm.state.value.recoverable.isEmpty())
            vm.onAction(BackupAction.Visible(false))
            runCurrent()
        }
    }

    // List rows: a finished backup still in app storage can be discarded; once gone it offers neither save nor discard.
    @Test fun aFinishedBackupInAppStorageCanBeDiscardedOnce() = runTest(timeout = 5.seconds) {
        val held = job("b1", BackupJobKind.BACKUP, BackupJobState.DONE).copy(archiveHeld = true)
        val backups = Backups().apply { listed = listOf(held, job("b0", BackupJobKind.BACKUP, BackupJobState.DONE)) }
        val vm = BackupViewModel(backups, Accounts("account"))
        val events = mutableListOf<BackupEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.toList(events) }
        vm.onAction(BackupAction.Open(false))
        runCurrent()
        vm.onAction(BackupAction.Discard("b0"))
        vm.onAction(BackupAction.Export("b0"))
        runCurrent()
        assertTrue("a backup no longer held offers nothing", backups.discarded.isEmpty() && events.isEmpty())
        vm.onAction(BackupAction.Exported("b0", Uri.parse("content://documents/2")))
        runCurrent()
        assertFalse("nor exports from a stale save result", backups.calls.any { it.startsWith("export") })
        vm.onAction(BackupAction.Discard("b1"))
        runCurrent()
        assertEquals(listOf("b1"), backups.discarded)
        assertNull(vm.state.value.problem)
        assertEquals(uiText(R.string.backup_discarded), vm.state.value.statusNote)
        assertEquals("ramflux-backup-1700000000.rfbackup", backupFileName(held))
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Glossary rule 2: progress phases are localized; an unknown one has no label rather than the raw value.
    @Test fun progressPhasesMapToLocalizedNamesAndUnknownOnesToNone() {
        assertEquals(R.string.backup_phase_messages, backupPhase("messages"))
        assertEquals(R.string.backup_phase_surfaces, backupPhase("surfaces"))
        assertEquals(R.string.backup_phase_identity, backupPhase("identity"))
        assertNull(backupPhase("future_category"))
    }

    // Audit round 3 probe P2: a second unknown outcome on another job never frees the first; each job is installed once.
    @Test fun auditR3ProbeP2SecondUnknownJobDoesNotFreeTheFirst() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm)
        backups.installResults += ClientResult.Unavailable(ClientFeature.ONBOARDING)
        vm.onAction(installNew("258036"))
        runCurrent()
        vm.onAction(BackupAction.Back)
        runCurrent()
        backups.verified = job("r2", BackupJobKind.RESTORE, BackupJobState.VERIFIED, newAccountArchive())
        vm.onAction(BackupAction.Picked(Uri.parse("content://documents/archive2")))
        runCurrent()
        vm.onAction(BackupAction.SubmitVerify(buffer("a long archive passphrase")))
        runCurrent()
        backups.finishVerify()
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        assertEquals("r2", vm.state.value.verified?.id)
        backups.installResults += ClientResult.Unavailable(ClientFeature.ONBOARDING)
        vm.onAction(installNew("111222"))
        runCurrent()
        assertEquals("the second unknown outcome joins the first", setOf("r1", "r2"), vm.state.value.unknownInstalls)
        vm.onAction(BackupAction.Back)
        runCurrent()
        assertTrue(backups.listed.any { it.id == "r1" && it.state == BackupJobState.VERIFIED })
        assertTrue(backups.listed.any { it.id == "r2" && it.state == BackupJobState.VERIFIED })
        for (id in listOf("r1", "r2")) {
            vm.onAction(BackupAction.Install(id))
            runCurrent()
            assertEquals("the $id row does not reopen install", BackupStep.LIST, vm.state.value.step)
            backups.installResults += refused("invalid_job_phase")
            vm.onAction(installNew("481937"))
            runCurrent()
        }
        assertEquals("r1 installed once only", 1, backups.calls.count { it.startsWith("install:null:r1:") })
        assertEquals("r2 installed once only", 1, backups.calls.count { it.startsWith("install:null:r2:") })
        assertEquals(setOf("r1", "r2"), vm.state.value.unknownInstalls)

        // Each settles on its own: Discard of r2 leaves r1 refused; then r1 reads installing.
        vm.onAction(BackupAction.Cancel("r2"))
        runCurrent()
        assertEquals(setOf("r1"), vm.state.value.unknownInstalls)
        vm.onAction(BackupAction.Install("r1"))
        runCurrent()
        assertEquals("r1 is still refused", BackupStep.LIST, vm.state.value.step)
        // A read that leaves r1 out settles nothing.
        val all = backups.listed
        backups.listed = all.filter { it.id != "r1" }
        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals("a missing row settles nothing", setOf("r1"), vm.state.value.unknownInstalls)
        backups.listed = all.map { if (it.id == "r1") it.copy(state = BackupJobState.INSTALLING) else it }
        backups.changes.emit(ClientResult.Ready(Unit))
        runCurrent()
        assertTrue(vm.state.value.unknownInstalls.isEmpty())
        assertEquals(2, backups.calls.count { it.startsWith("install") })
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }

    // Glossary rule 7: a full unknown-install record refuses a new install without marking that job; it stays installable later.
    @Test fun aFullUnknownInstallRecordRefusesANewInstallWithoutMarkingIt() = runTest(timeout = 5.seconds) {
        val backups = Backups()
        val vm = BackupViewModel(backups, Accounts(null))
        atInstall(backups, vm)
        backups.installResults += refused(UNKNOWN_INSTALLS_FULL)
        vm.onAction(installNew("258036"))
        runCurrent()
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        assertTrue("the refused job is not marked unknown", vm.state.value.unknownInstalls.isEmpty())
        assertEquals(uiText(R.string.backup_unknown), vm.state.value.problem)
        vm.onAction(installNew("258036"))
        runCurrent()
        assertEquals(2, backups.calls.count { it.startsWith("install:null:r1:") })
        assertEquals(BackupStep.INSTALLING, vm.state.value.step)
        vm.onAction(BackupAction.Visible(false))
        runCurrent()
    }
}
