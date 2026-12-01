// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.onboarding
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.collections.immutable.persistentListOf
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

/** The restore states that follow one job: checking, the preview facts, the setup refusal, done, and the job list rows. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1000dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class BackupScreenshotTest(private val case: Case, private val localeTag: String) {
    enum class Case { CREATE, VERIFYING, INSTALL_NEW, SETUP_REQUIRED, INSTALLING, RESTORED, LIST }

    @get:Rule val compose = createComposeRule()

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}")
        fun cases(): List<Array<Any>> = Case.entries.flatMap { case -> listOf("en", "zh-CN").map { arrayOf<Any>(case, it) } }

        private val archive = BackupArchive("acct-restored", "Lin", 1_700_000_000, merge = false)
        private val counts =
            BackupCounts(contacts = 3, conversations = 2, messages = 40, groups = 1, attachments = 5, attachmentBytes = 9_000)
        private fun job(id: String, state: BackupJobState, failure: String? = null, installed: String? = null, networking: String? = null) =
            BackupJob(
                id, BackupJobKind.RESTORE, state, 1_700_000_000, null, "messages", 1, 4, 10, 100,
                archive.takeIf { state != BackupJobState.VERIFYING }, installed, failure, false, counts, networking
            )
    }

    private fun state(): BackupState {
        val checking = job("r1", BackupJobState.VERIFYING)
        val verified = job("r1", BackupJobState.VERIFIED)
        val installing = job("r1", BackupJobState.INSTALLING)
        val done = job("r1", BackupJobState.DONE, installed = "acct-restored", networking = BackupJob.NETWORKING_PENDING)
        val base = BackupState(freshInstall = true, ready = true)
        return when (case) {
            Case.CREATE -> base.copy(freshInstall = false, account = "account", step = BackupStep.CREATE)
            Case.VERIFYING -> base.copy(step = BackupStep.VERIFYING, following = "r1", jobs = persistentListOf(checking))
            Case.INSTALL_NEW -> base.copy(step = BackupStep.INSTALL, verified = verified, jobs = persistentListOf(verified))
            Case.SETUP_REQUIRED -> base.copy(
                step = BackupStep.INSTALL,
                verified = verified,
                jobs = persistentListOf(verified),
                problem = uiText(R.string.backup_restore_setup_required)
            )
            Case.INSTALLING -> base.copy(step = BackupStep.INSTALLING, following = "r1", jobs = persistentListOf(installing))
            Case.RESTORED -> base.copy(step = BackupStep.RESTORED, restored = done, jobs = persistentListOf(done))
            Case.LIST -> base.copy(
                jobs = persistentListOf(
                    job("r3", BackupJobState.VERIFIED),
                    done.copy(id = "r2"),
                    job("r0", BackupJobState.FAILED, failure = "wrong_passphrase")
                )
            )
        }
    }

    @Test fun screen() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(localeTag))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(400.dp, 900.dp))) {
                    RamfluxTheme(false) { BackupScreen(state(), {}) }
                }
            }
        }
        when (case) {
            Case.CREATE -> compose.onNodeWithTag("backup-passphrase-repeat", useUnmergedTree = true).assertExists()
            Case.VERIFYING -> compose.onNodeWithTag("backup-following-cancel").assertExists()
            Case.INSTALL_NEW, Case.SETUP_REQUIRED -> {
                compose.onNodeWithTag("backup-restore-mode").assertExists()
                compose.onNodeWithTag("backup-count-messages").assertExists()
                compose.onNodeWithTag("backup-install-cancel").assertExists()
            }
            Case.INSTALLING -> compose.onNodeWithTag("backup-following-cancel").assertDoesNotExist()
            Case.RESTORED -> {
                compose.onNodeWithTag("backup-restored-networking").assertExists()
                compose.onNodeWithTag("backup-unlock-restored").assertExists()
                compose.onNodeWithTag("backup-recover-networking").assertExists()
            }
            Case.LIST -> {
                compose.onNodeWithTag("job-install", useUnmergedTree = true).assertExists()
                compose.onNodeWithTag("job-recover", useUnmergedTree = true).assertExists()
                // A localized reason, never the SDK code.
                compose.onNodeWithText("wrong_passphrase").assertDoesNotExist()
            }
        }
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/backup-${case.name}-$localeTag.png")
    }
}
