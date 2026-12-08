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
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.*
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Every backup and restore state: create, checking, the preview with the new account code entered twice (empty and
 * mismatched), the setup refusal at the code fields, restoring, done (new account, merge), the networking recovery
 * confirmation, the merge confirmation, the job list (with and without a recovery confirmation), and an unknown install
 * outcome on the install step and in the job list (glossary rule 7). In English and
 * Chinese, light and dark, at font scale 1.0 and 2.0 (400 dp wide; tall frames, so each whole page is in view).
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1000dp-h3000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class BackupScreenshotTest(private val case: Case, private val localeTag: String, private val dark: Boolean, private val scale: Float) {
    enum class Case {
        CREATE,
        VERIFYING,
        INSTALL_NEW,
        CODE_MISMATCH,
        SETUP_REQUIRED,
        INSTALLING,
        RESTORED,
        RECOVER_CONFIRM,
        RESTORED_MERGE,
        MERGE_CONFIRM,
        LIST,
        LIST_RECOVER_CONFIRM,
        INSTALL_UNKNOWN,
        LIST_UNKNOWN
    }

    @get:Rule val compose = createComposeRule()

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}-dark{2}-{3}")
        fun cases(): List<Array<Any>> = Case.entries.flatMap { case ->
            listOf("en", "zh-CN").flatMap { locale ->
                listOf(false, true).flatMap { dark -> listOf(1f, 2f).map { scale -> arrayOf<Any>(case, locale, dark, scale) } }
            }
        }

        private val archive = BackupArchive("acct-restored", "Lin", 1_700_000_000, merge = false)
        private val mergeArchive = BackupArchive("account", "Work", 1_700_000_000, merge = true)
        private val counts =
            BackupCounts(contacts = 3, conversations = 2, messages = 40, groups = 1, attachments = 5, attachmentBytes = 9_000)
        private fun job(
            id: String,
            state: BackupJobState,
            failure: String? = null,
            installed: String? = null,
            networking: String? = null,
            archive: BackupArchive? = this.archive.takeIf { state != BackupJobState.VERIFYING && failure == null },
            kind: BackupJobKind = BackupJobKind.RESTORE,
            category: String = "messages"
        ) = BackupJob(
            id, kind, state, 1_700_000_000, null, category, 1, 4, 10, 100,
            archive, installed, failure, false, counts, networking
        )
    }

    private fun state(): BackupState {
        val checking = job("r1", BackupJobState.VERIFYING)
        val verified = job("r1", BackupJobState.VERIFIED)
        val installing = job("r1", BackupJobState.INSTALLING, category = "attachments")
        val done = job("r1", BackupJobState.DONE, installed = "acct-restored", networking = BackupJob.NETWORKING_PENDING)
        val merged = job("r1", BackupJobState.DONE, installed = "account", archive = mergeArchive)
        val base = BackupState(freshInstall = true, ready = true)
        val list = base.copy(
            freshInstall = false,
            account = "account",
            recoverable = persistentSetOf("acct-restored"),
            jobs = persistentListOf(
                job("b2", BackupJobState.WRITING, kind = BackupJobKind.BACKUP, archive = null, category = "attachments"),
                job("r3", BackupJobState.VERIFIED),
                done.copy(id = "r2"),
                job("b1", BackupJobState.DONE, kind = BackupJobKind.BACKUP, archive = null).copy(archiveHeld = true),
                job("r0", BackupJobState.FAILED, failure = "wrong_passphrase")
            )
        )
        return when (case) {
            Case.CREATE -> base.copy(freshInstall = false, account = "account", step = BackupStep.CREATE)
            Case.VERIFYING -> base.copy(step = BackupStep.VERIFYING, following = "r1", jobs = persistentListOf(checking))
            Case.INSTALL_NEW, Case.CODE_MISMATCH -> base.copy(
                step = BackupStep.INSTALL,
                verified = verified,
                jobs = persistentListOf(verified)
            )
            Case.SETUP_REQUIRED -> base.copy(
                step = BackupStep.INSTALL,
                verified = verified,
                jobs = persistentListOf(verified),
                codeProblem = uiText(R.string.backup_restore_setup_required)
            )
            Case.INSTALLING -> base.copy(step = BackupStep.INSTALLING, following = "r1", jobs = persistentListOf(installing))
            Case.RESTORED -> base.copy(step = BackupStep.RESTORED, restored = done, jobs = persistentListOf(done))
            Case.RECOVER_CONFIRM ->
                base.copy(step = BackupStep.RESTORED, restored = done, jobs = persistentListOf(done), confirmRecover = "acct-restored")
            Case.RESTORED_MERGE -> base.copy(freshInstall = false, account = "account", step = BackupStep.RESTORED, restored = merged)
            Case.MERGE_CONFIRM -> {
                val checked = job("r1", BackupJobState.VERIFIED, archive = mergeArchive)
                base.copy(
                    freshInstall = false,
                    account = "account",
                    step = BackupStep.INSTALL,
                    verified = checked,
                    jobs = persistentListOf(checked),
                    confirmMerge = true
                )
            }
            Case.LIST -> list
            Case.LIST_RECOVER_CONFIRM -> list.copy(confirmRecover = "acct-restored")
            Case.INSTALL_UNKNOWN -> base.copy(
                step = BackupStep.INSTALL,
                verified = verified,
                jobs = persistentListOf(verified),
                following = "r1",
                unknownInstalls = persistentSetOf("r1")
            )
            Case.LIST_UNKNOWN -> list.copy(unknownInstalls = persistentSetOf("r3"), following = "r3")
        }
    }

    @Test fun screen() {
        var root: View? = null
        compose.setContent {
            root = LocalView.current
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(localeTag))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(400.dp, if (scale > 1f) 2800.dp else 1400.dp))) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale)) {
                        RamfluxTheme(dark) { BackupScreen(state(), {}) }
                    }
                }
            }
        }
        compose.waitForIdle()
        if (case == Case.CODE_MISMATCH) {
            compose.runOnIdle {
                root!!.secretField("backup-new-code").type("258036")
                root!!.secretField("backup-new-code-repeat").type("258037")
            }
            compose.waitForIdle()
        }
        // Raw SDK values never reach the screen.
        for (raw in listOf("messages", "attachments", "wrong_passphrase", "networking_pending")) {
            compose.onAllNodesWithText(raw, substring = true).assertCountEquals(0)
        }
        when (case) {
            Case.CREATE -> compose.onNodeWithTag("backup-passphrase-repeat", useUnmergedTree = true).assertExists()
            Case.VERIFYING -> compose.onNodeWithTag("backup-following-cancel").assertExists()
            Case.INSTALL_NEW, Case.SETUP_REQUIRED, Case.CODE_MISMATCH -> {
                compose.onNodeWithTag("backup-restore-mode").assertExists()
                compose.onNodeWithTag("backup-new-code-repeat-slots", useUnmergedTree = true).assertExists()
                compose.onNodeWithTag("backup-code-help").assertExists()
                compose.onNodeWithTag("backup-install-new").assertIsNotEnabled()
                compose.onNodeWithTag("backup-problem").assertDoesNotExist()
            }
            Case.INSTALLING -> compose.onNodeWithTag("backup-following-cancel").assertDoesNotExist()
            Case.RESTORED -> {
                compose.onNodeWithTag("backup-restored-networking").assertExists()
                compose.onNodeWithTag("backup-unlock-restored").assertExists()
                compose.onNodeWithTag("backup-recover-networking").assertExists()
            }
            Case.RECOVER_CONFIRM -> {
                compose.onNodeWithTag("backup-recover-continue").assertExists()
                compose.onNodeWithTag("backup-recover-networking").assertDoesNotExist()
            }
            Case.RESTORED_MERGE -> {
                compose.onNodeWithTag("backup-restored-merged").assertExists()
                compose.onNodeWithTag("backup-unlock-restored").assertDoesNotExist()
                compose.onNodeWithTag("backup-recover-networking").assertDoesNotExist()
            }
            Case.MERGE_CONFIRM -> compose.onNodeWithTag("backup-merge-confirm").assertExists()
            Case.LIST -> {
                compose.onNodeWithTag("job-install", useUnmergedTree = true).assertExists()
                compose.onNodeWithTag("job-recover", useUnmergedTree = true).assertExists()
                compose.onAllNodesWithTag("job-discard", useUnmergedTree = true).assertCountEquals(2)
            }
            Case.LIST_RECOVER_CONFIRM -> compose.onNodeWithTag("job-recover-continue", useUnmergedTree = true).assertExists()
            Case.INSTALL_UNKNOWN -> {
                compose.onNodeWithTag("backup-install-wait").assertExists()
                compose.onNodeWithTag("backup-install-discard").assertExists()
                compose.onNodeWithTag("backup-install-new").assertDoesNotExist()
            }
            Case.LIST_UNKNOWN -> {
                compose.onNodeWithTag("job-install-unknown", useUnmergedTree = true).assertExists()
                compose.onNodeWithTag("job-install", useUnmergedTree = true).assertDoesNotExist()
            }
        }
        val theme = if (dark) "dark" else "light"
        val font = if (scale > 1f) "font2" else "font1"
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/backup-${case.name}-$localeTag-$theme-$font.png")
    }
}

private fun ErasableSecretView.type(text: String) {
    val connection = onCreateInputConnection(EditorInfo())
    check(connection is BaseInputConnection) { "secret field did not return its input connection" }
    assertTrue(connection.commitText(text, 1))
}

private fun View.secretField(tag: String): ErasableSecretView {
    val found = findSecretField(tag)
    check(found != null) { "missing secret field $tag" }
    return found
}

private fun View.findSecretField(tag: String): ErasableSecretView? {
    if (this is ErasableSecretView && this.tag == tag) return this
    if (this !is ViewGroup) return null
    for (index in 0 until childCount) {
        getChildAt(index).findSecretField(tag)?.let { return it }
    }
    return null
}
