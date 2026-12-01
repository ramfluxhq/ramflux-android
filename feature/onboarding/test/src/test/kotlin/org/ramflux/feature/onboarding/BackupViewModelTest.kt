// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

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
        override suspend fun jobs(account: String?) = ClientResult.Ready(listed).also { calls += "jobs:$account" }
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
            return installResults.removeFirstOrNull() ?: ClientResult.Ready(job(job, BackupJobKind.RESTORE, BackupJobState.INSTALLING))
        }
        override suspend fun cancel(account: String?, job: String): ClientResult<BackupJob> {
            calls += "cancel:$job"
            val cancelled = job(job, BackupJobKind.RESTORE, BackupJobState.CANCELLED)
            listed = listed.map { if (it.id == job) cancelled else it }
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
    private class Accounts(private val active: String?) : AccountAccessRepository {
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

    @Test fun settingsCreatesABackupFromAnErasableBufferAndSavesItThroughTheSystemPicker() = runTest(timeout = 5.seconds) {
        val backups = Backups().apply { listed = listOf(job("done", BackupJobKind.BACKUP, BackupJobState.DONE)) }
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
        vm.onAction(BackupAction.InstallNew(code))
        runCurrent()
        assertTrue(code.isEmpty())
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
        vm.onAction(BackupAction.InstallNew(buffer("258036")))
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
        vm.onAction(BackupAction.InstallNew(first))
        runCurrent()
        assertTrue(first.isEmpty())
        assertEquals(BackupStep.INSTALL, vm.state.value.step)
        assertEquals("r1", vm.state.value.verified?.id)
        assertEquals(uiText(R.string.backup_restore_setup_required), vm.state.value.problem)
        vm.onAction(BackupAction.InstallNew(buffer("481937")))
        runCurrent()
        assertEquals(listOf("install:null:r1:258036", "install:null:r1:481937"), backups.calls.filter { it.startsWith("install") })
        assertEquals(BackupStep.INSTALLING, vm.state.value.step)
        assertEquals("r1", vm.state.value.following)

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
        vm.onAction(BackupAction.RecoverNetworking("acct"))
        runCurrent()
        assertEquals(listOf(BackupEvent.Unlock("acct"), BackupEvent.Recover("acct")), events)
        vm.onAction(BackupAction.Finish)
        assertEquals(BackupStep.LIST, vm.state.value.step)
        // The separate entry stays on the finished restore row.
        vm.onAction(BackupAction.RecoverNetworking("acct"))
        vm.onAction(BackupAction.RecoverNetworking("stranger"))
        runCurrent()
        assertEquals(BackupEvent.Recover("acct"), events.last())
        assertEquals(3, events.size)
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
}
