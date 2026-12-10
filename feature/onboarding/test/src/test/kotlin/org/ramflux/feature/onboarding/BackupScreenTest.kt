// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.*
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Behaviour of the restore page that a screenshot cannot show: the two code entries, the refusals, and who sees recovery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h2000dp")
@OptIn(ExperimentalTestApi::class)
class BackupScreenTest {
    @get:Rule val compose = createComposeRule()

    private val archive = BackupArchive("acct", "Lin", 1_700_000_000, merge = false)
    private fun job(
        id: String,
        state: BackupJobState,
        archive: BackupArchive? = this.archive,
        installed: String? = null,
        networking: String? = null,
        category: String = "messages"
    ) = BackupJob(
        id, BackupJobKind.RESTORE, state, 1_700_000_000, null, category, 1, 4, 10, 100,
        archive, installed, null, false, null, networking
    )
    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    private fun show(state: BackupState, actions: MutableList<BackupAction> = mutableListOf()): View {
        var root: View? = null
        compose.setContent {
            root = LocalView.current
            RamfluxTheme(false) { BackupScreen(state, { actions += it }) }
        }
        compose.waitForIdle()
        return root!!
    }

    private fun View.type(tag: String, value: String) {
        val field = secret(tag)
        compose.runOnIdle {
            val connection = field.onCreateInputConnection(EditorInfo())
            check(connection is BaseInputConnection)
            connection.setSelection(0, field.secretLength())
            assertTrue(connection.commitText(value, 1))
        }
        compose.waitForIdle()
    }

    @Test fun theNewCodeIsEnteredTwiceAndOnlyMatchingUsableCodesEnableRestore() {
        val verified = job("r1", BackupJobState.VERIFIED)
        val actions = mutableListOf<BackupAction>()
        val root =
            show(
                BackupState(
                    freshInstall = true,
                    ready = true,
                    step = BackupStep.INSTALL,
                    verified = verified,
                    jobs = persistentListOf(verified)
                ),
                actions
            )
        val install = compose.onNodeWithTag("backup-install-new")
        install.assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.backup_code_help)).assertExists()

        root.type("backup-new-code", "258036")
        install.assertIsNotEnabled()
        root.type("backup-new-code-repeat", "258037")
        install.assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.backup_code_mismatch), useUnmergedTree = true).assertExists()
        compose.onNodeWithText(text(R.string.backup_code_refused), useUnmergedTree = true).assertDoesNotExist()

        root.type("backup-new-code-repeat", "258036")
        compose.onNodeWithText(text(R.string.backup_code_mismatch), useUnmergedTree = true).assertDoesNotExist()
        install.assertIsEnabled().performClick()
        compose.waitForIdle()
        val sent = actions.filterIsInstance<BackupAction.InstallNew>().single()
        // The page hands over both buffers as typed; the view model compares and wipes them.
        assertEquals("258036", String(sent.code.owned()))
        assertEquals("258036", String(sent.repeat.owned()))
    }

    @Test fun aTrivialCodeShowsOnlyItsRuleRefusalNeverTheMismatchToo() {
        val verified = job("r1", BackupJobState.VERIFIED)
        val root =
            show(
                BackupState(
                    freshInstall = true,
                    ready = true,
                    step = BackupStep.INSTALL,
                    verified = verified,
                    jobs = persistentListOf(verified)
                )
            )
        root.type("backup-new-code", "123456")
        root.type("backup-new-code-repeat", "258036")
        compose.onNodeWithText(text(R.string.backup_code_refused), useUnmergedTree = true).assertExists()
        compose.onNodeWithText(text(R.string.backup_code_mismatch), useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("backup-install-new").assertIsNotEnabled()
    }

    @Test fun setupRequiredIsARefusalAtTheCodeFieldsNotAPageLine() {
        val verified = job("r1", BackupJobState.VERIFIED)
        val root = show(
            BackupState(
                freshInstall = true,
                ready = true,
                step = BackupStep.INSTALL,
                verified = verified,
                jobs = persistentListOf(verified),
                codeProblem = uiText(R.string.backup_restore_setup_required)
            )
        )
        compose.onNodeWithTag("backup-problem").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.backup_restore_setup_required), useUnmergedTree = true).assertExists()
        root.type("backup-new-code", "2")
        compose.onNodeWithText(text(R.string.backup_restore_setup_required), useUnmergedTree = true).assertDoesNotExist()
    }

    // Glossary rule 7: the install step of an unknown outcome offers only Wait and Discard, with the rule-7 message.
    @Test fun anUnknownInstallOutcomeOffersOnlyWaitAndDiscard() {
        val verified = job("r1", BackupJobState.VERIFIED)
        val actions = mutableListOf<BackupAction>()
        show(
            BackupState(
                freshInstall = true,
                ready = true,
                step = BackupStep.INSTALL,
                verified = verified,
                jobs = persistentListOf(verified),
                unknownInstalls = persistentSetOf("r1"),
                following = "r1"
            ),
            actions
        )
        compose.onNodeWithText(text(R.string.backup_install_unknown), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("backup-new-code-form").assertDoesNotExist()
        compose.onNodeWithTag("backup-install-new").assertDoesNotExist()
        compose.onNodeWithTag("backup-install-wait").performClick()
        compose.onNodeWithTag("backup-install-discard").performClick()
        assertEquals(listOf(BackupAction.Back, BackupAction.Cancel("r1")), actions)
    }

    // Glossary rule 7: in the list, the unknown job's row has no Install, only Discard and check again.
    @Test fun theListRowOfAnUnknownInstallOffersOnlyDiscard() {
        val verified = job("r1", BackupJobState.VERIFIED)
        val actions = mutableListOf<BackupAction>()
        show(
            BackupState(freshInstall = true, ready = true, jobs = persistentListOf(verified), unknownInstalls = persistentSetOf("r1")),
            actions
        )
        compose.onNodeWithTag("job-install-unknown", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("job-install").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.backup_install_discard_check), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("job-discard", useUnmergedTree = true).performClick()
        assertEquals(listOf<BackupAction>(BackupAction.Cancel("r1")), actions)
    }

    // Glossary rule 7 (audit round 3): every marked row shows the rule-7 state, not only the latest; an unmarked one keeps Install.
    @Test fun everyMarkedRowShowsTheUnknownInstallState() {
        val rows = persistentListOf(
            job("r1", BackupJobState.VERIFIED),
            job("r2", BackupJobState.VERIFIED),
            job("r3", BackupJobState.VERIFIED)
        )
        val actions = mutableListOf<BackupAction>()
        show(BackupState(freshInstall = true, ready = true, jobs = rows, unknownInstalls = persistentSetOf("r1", "r2")), actions)
        compose.onAllNodesWithTag("job-install-unknown", useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodesWithTag("job-install", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithTag("job-install", useUnmergedTree = true)[0].performClick()
        assertEquals(listOf<BackupAction>(BackupAction.Install("r3")), actions)
    }

    @Test fun aDoneRowWithoutItsArchiveIsNotTakenForANewAccount() {
        val done = job("r1", BackupJobState.DONE, archive = null, installed = "acct", networking = BackupJob.NETWORKING_PENDING)
        show(BackupState(freshInstall = true, ready = true, step = BackupStep.RESTORED, restored = done))
        compose.onNodeWithTag("backup-restored-title").assertExists()
        compose.onNodeWithTag("backup-unlock-restored").assertDoesNotExist()
        compose.onNodeWithTag("backup-recover-networking").assertDoesNotExist()
        compose.onNodeWithTag("backup-restored-networking").assertDoesNotExist()
        // "Content restored" is the title only, never repeated in the body.
        compose.onAllNodesWithText(text(R.string.backup_restored_title), substring = true).assertCountEquals(1)
    }

    @Test fun theListOffersRecoveryOnlyForAccountsTheDeviceIsNotAuthorizedFor() {
        val pending = job("r1", BackupJobState.DONE, installed = "acct", networking = BackupJob.NETWORKING_PENDING)
        val actions = mutableListOf<BackupAction>()
        show(BackupState(ready = true, account = "a", jobs = persistentListOf(pending)), actions)
        compose.onNodeWithTag("job-recover", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Lin", useUnmergedTree = true).assertExists()
    }

    @Test fun theListRowConfirmsBeforeRecoveryStarts() {
        val pending = job("r1", BackupJobState.DONE, installed = "acct", networking = BackupJob.NETWORKING_PENDING)
        val actions = mutableListOf<BackupAction>()
        show(
            BackupState(
                ready = true,
                account = "a",
                jobs = persistentListOf(pending),
                recoverable = persistentSetOf("acct"),
                confirmRecover = "acct"
            ),
            actions
        )
        compose.onNodeWithText(text(R.string.backup_recover_confirm_body), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("job-recover", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("job-recover-continue", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("job-recover-dismiss", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(listOf(BackupAction.ConfirmRecover, BackupAction.DismissRecover), actions)
    }

    @Test fun progressShowsTheLocalizedPhaseAndLeavesUnknownPhasesOut() {
        show(
            BackupState(
                ready = true,
                account = "a",
                jobs = persistentListOf(
                    job("r1", BackupJobState.INSTALLING),
                    job("r2", BackupJobState.VERIFYING, category = "future_phase")
                )
            )
        )
        compose.onNodeWithText("10% · " + text(R.string.backup_phase_messages), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("10%", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("future_phase", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }
}

private fun View.secret(tag: String): ErasableSecretView = findSecret(tag) ?: error("missing secret field $tag")

private fun View.findSecret(tag: String): ErasableSecretView? {
    if (this is ErasableSecretView && this.tag == tag) return this
    if (this !is ViewGroup) return null
    for (index in 0 until childCount) getChildAt(index).findSecret(tag)?.let { return it }
    return null
}
