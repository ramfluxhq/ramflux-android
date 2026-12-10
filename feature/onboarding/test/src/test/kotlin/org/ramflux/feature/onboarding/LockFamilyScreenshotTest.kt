// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import java.lang.reflect.Proxy
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountCodeRefusal
import org.ramflux.data.AccountSecurityRepository
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.AppLockState
import org.ramflux.data.AppLockStatus
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.shortAccountId
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The lock family: the cover over the presented account (code form, wrong code, attempts
 * used up, remove confirmation), the only account's lock page (named, unnamed, attempts used up) with "Add another account",
 * the account list and a row's lock page (unnamed and named), and the recovery pages (onboarding's and the cover's, Details
 * expanded, a refused phrase), in English and Chinese, light and dark, portrait and landscape, and at the largest font scale
 * for the list, both lock pages and both recovery forms.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1000dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class, ExperimentalRoborazziApi::class)
class LockFamilyScreenshotTest(
    private val case: String,
    private val localeTag: String,
    private val landscape: Boolean,
    private val dark: Boolean,
    private val scale: Float
) {
    @get:Rule val compose = createComposeRule()

    companion object {
        private val CASES = listOf(
            "cover", "cover-wrong", "cover-exhausted", "cover-exhausted-wrong", "cover-remove", "cover-remove-ack", "page",
            "page-unnamed", "page-exhausted", "page-wait", "list", "list-row", "list-row-named", "list-row-wait",
            "list-row-wrong-attempts", "recovery", "recovery-details", "recovery-onboarding", "recovery-onboarding-refused",
            "recovery-onboarding-320", "recovery-onboarding-refused-320", "recovery-cover", "recovery-refused",
            "recovery-long-phrase", "backup-passphrase"
        )

        /**
         * The largest font scale (200 %): the list, the lock pages (code form, wrong code, wait, attempts used up), the remove
         * confirmation, both recovery forms, the recovery chooser with and without a refusal, and onboarding's recovery form
         * scrolled to its end above the pinned Recover.
         */
        private val SCALED = listOf(
            "list", "list-row", "list-row-wait", "page", "page-wait", "page-exhausted", "cover", "cover-wrong", "cover-exhausted",
            "cover-exhausted-wrong", "cover-remove", "recovery", "recovery-cover", "recovery-onboarding",
            "recovery-onboarding-refused", "recovery-onboarding-320", "recovery-onboarding-refused-320", "recovery-scrolled",
            "recovery-long-phrase"
        )

        /** A fixture phrase as long as a 24-word phrase (not a real recovery phrase). */
        private val LONG_PHRASE = (1..24).joinToString(" ") { "example" + it.toString().padStart(2, '0') }

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}-landscape{2}-dark{3}-scale{4}")
        fun cases(): List<Array<Any>> = buildList {
            for (tag in listOf("en", "zh-CN")) for (landscape in listOf(false, true)) for (dark in listOf(false, true)) {
                for (case in CASES) add(arrayOf(case, tag, landscape, dark, 1f))
                for (case in SCALED) add(arrayOf(case, tag, landscape, dark, 2f))
            }
        }

        private const val ID_A = "account-AbCdEfGhIjKlMnOp"

        /** The throttle core holds after wrong codes in the wait case. */
        private const val WAIT_SECS = 300L

        /** A name column starved by a wide action is one glyph wide; "Work" needs far more than this at any scale. */
        private val MIN_NAME_WIDTH = 32.dp

        // Its avatar tone differs from A's (the tone is derived from the id).
        private const val ID_B = "account-QrStUvWxYz012347"
    }

    private val accounts = FakeAccountAccess().apply {
        listing = {
            ClientResult.Ready(
                AccountCatalog(listOf(AccountSummary(ID_A, "Work", false, "locked"), AccountSummary(ID_B, null, false, "locked")), null)
            )
        }
        if (case == "cover-wrong") {
            unlockResult = ClientResult.Failed(
                // Core reports the attempts left before exhaustion on the refusal: the line carries the count.
                ClientProblem(
                    ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "AuthFailed", check = "wrong_passphrase",
                    codeAttemptsLeft = 3
                )
            )
        }
    }
    private val session = FakeOnboardingSession()
    private val exhausted = case.contains("-exhausted")

    /** Only the app-lock state is read by the cover; it is on and locked, with no wait, attempts left or used up. */
    private val security = Proxy.newProxyInstance(
        AccountSecurityRepository::class.java.classLoader,
        arrayOf(AccountSecurityRepository::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "appLockState" -> ClientResult.Ready(
                AppLockStatus(
                    true,
                    0L,
                    AppLockState.LOCKED,
                    codeRetryAfterSecs = if (case.endsWith("-wait")) WAIT_SECS else null,
                    codeAttemptsExhausted = exhausted
                )
            )
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            "toString" -> "LockFamilySecurity"
            else -> ClientResult.Unavailable(ClientFeature.SETTINGS)
        }
    } as AccountSecurityRepository

    @Test fun screen() {
        // The remove confirmation is a dialog window, which reads the activity's configuration, not the override.
        if (localeTag == "zh-CN") RuntimeEnvironment.setQualifiers("+zh-rCN")
        if (landscape) RuntimeEnvironment.setQualifiers("+land")
        if (dark) RuntimeEnvironment.setQualifiers("+night")
        // The cover's remove dialog is drawn in a window of the page's own size, so its width is the phone's.
        if (case.startsWith("cover-remove")) RuntimeEnvironment.setQualifiers(if (landscape) "+w800dp-h400dp" else "+w400dp-h800dp")
        // The dialog window takes its font scale from the configuration as well.
        if (scale != 1f) RuntimeEnvironment.setFontScale(scale)
        val covered = case.startsWith("cover") || case.startsWith("page")
        val bound = if (case == "page-unnamed") ID_B else ID_A
        session.status.value = session.status.value.copy(
            appLock = if (covered) AppLockPhase.LOCKED else AppLockPhase.OPEN,
            appLockEnabled = true,
            appLockAccount = bound,
            appLockPage = case.startsWith("page")
        )
        val lock = AppLockViewModel(accounts, security, session)
        if (case == "cover-exhausted-wrong") {
            // The one further try after an accepted phrase was a wrong code: the line sits directly above Recover.
            lock.startRecovery()
            lock.recoveryRefused(AccountCodeRefusal.WRONG_CODE)
        }
        val rows = persistentListOf(
            AccountItem(ID_A, "Work", uiText(R.string.ui_locked), false),
            AccountItem(ID_B, "", uiText(R.string.ui_locked), false)
        )
        val onboarding = OnboardingState(sessionReady = true, accountsLoaded = true, nodesLoaded = true, accounts = rows)
        val recovering = onboarding.copy(page = OnboardingPage.RECOVER, recovery = RecoveryFacts(ID_A, "f".repeat(64)))
        // The chooser after a refused phrase: the view model names the refused account and its short id.
        val refused = onboarding.copy(
            page = OnboardingPage.RECOVER,
            notice = OnboardingNotice(
                uiText(
                    R.string.ui_recover_phrase_mismatch_named,
                    UiText.Untrusted("Work"),
                    UiText.Code(shortAccountId(ID_A).replace(' ', Char(0x00A0)))
                ),
                accountId = ID_A
            )
        )
        val rowPage = onboarding.copy(page = OnboardingPage.LOCAL_UNLOCK, unlockAccountId = ID_A, unlockFromList = true)
        val entry = RecoveryEntry()
        if (case == "recovery-long-phrase") {
            entry.phrase.replace(LONG_PHRASE.toCharArray())
            entry.code.replace("482915".toCharArray())
        }
        compose.setContent {
            Frame {
                when (case) {
                    "cover", "cover-wrong", "cover-exhausted", "cover-exhausted-wrong", "cover-remove", "cover-remove-ack" ->
                        AppLockCover(lock)
                    // A row's page during the throttle wait, and after a wrong code when core reports the attempts left.
                    "list-row-wait" -> OnboardingScreen(rowPage.copy(unlockWaitSecs = WAIT_SECS, unlockWaitStarts = 1), {})
                    "list-row-wrong-attempts" -> OnboardingScreen(
                        rowPage.copy(notice = OnboardingNotice(UiText.Quantity(R.plurals.app_lock_code_wrong_attempts, 3uL))),
                        {}
                    )
                    "page", "page-unnamed", "page-exhausted", "page-wait" -> AppLockCover(lock, asPage = true)
                    "list" -> OnboardingScreen(onboarding, {})
                    "list-row", "list-row-named", "list-row-wait" -> OnboardingScreen(
                        onboarding.copy(
                            page = OnboardingPage.LOCAL_UNLOCK,
                            unlockAccountId = if (case == "list-row") ID_B else ID_A,
                            unlockFromList = true,
                            // A code tried inside core's wait: the notice is the wait plural, rendered with its String argument.
                            notice = OnboardingNotice(UiText.Quantity(R.plurals.ui_code_retry_later, WAIT_SECS.toULong()))
                                .takeIf { case == "list-row-wait" }
                        ),
                        {}
                    )
                    "recovery", "recovery-details", "recovery-scrolled" -> OnboardingScreen(recovering, {})
                    // Onboarding's recovery chooser: each account row with a compact Recover.
                    "recovery-onboarding", "recovery-onboarding-320" -> OnboardingScreen(onboarding.copy(page = OnboardingPage.RECOVER), {})
                    // Onboarding's recovery after a refused phrase: core ended the ceremony, the accounts are offered again.
                    "recovery-onboarding-refused", "recovery-onboarding-refused-320" -> OnboardingScreen(refused, {})
                    // The backup passphrase uses the same outlined secret field.
                    "backup-passphrase" -> BackupScreen(BackupState(ready = true, step = BackupStep.CREATE), {})
                    // The cover's recovery: the form, and after a refused phrase the form again with the status line under it.
                    else -> LockRecoveryScreen(
                        ID_A,
                        "Work",
                        if (case == "recovery-refused") uiText(R.string.app_lock_phrase_wrong) else null,
                        recovering,
                        remember { entry },
                        {},
                        {}
                    )
                }
            }
        }
        compose.waitForIdle()
        val name = "build/outputs/roborazzi/lock-family-$case-${if (dark) "dark" else "light"}-$localeTag-" +
            "${if (landscape) "landscape" else "portrait"}-${(scale * 100).toInt()}.png"
        when (case) {
            "cover-remove", "cover-remove-ack" -> {
                lock.requestRemove()
                compose.waitForIdle()
                // The confirmation opens with focus on Cancel, in touch mode, and the title in view;
                // Remove stays disabled until "I understand".
                compose.onNodeWithTag("remove-cancel").assertIsFocused()
                compose.onNodeWithTag("remove-dialog-title").assertIsDisplayed()
                compose.onNodeWithTag("remove-confirm").assertIsNotEnabled()
                if (case == "cover-remove-ack") {
                    compose.onNodeWithTag("remove-understand").performScrollTo().performClick()
                    compose.waitForIdle()
                    compose.onNodeWithTag("remove-confirm").assertIsEnabled()
                }
                captureScreenRoboImage(name)
                if (scale != 1f) {
                    // At the largest text the body scrolls between the pinned title and the pinned actions.
                    compose.onNodeWithTag("remove-understand").performScrollTo()
                    compose.waitForIdle()
                    compose.onNodeWithTag("remove-dialog-title").assertIsDisplayed()
                    captureScreenRoboImage(name.replace("cover-remove", "cover-remove-scrolled"))
                }
                return
            }
            "cover-wrong" -> {
                lock.unlock(ErasableBuffer().apply { replace("482915".toCharArray()) })
                compose.waitForIdle()
                // The refusal is brought into view, also at the largest text in landscape.
                compose.onNodeWithTag("app-lock-notice").assertIsDisplayed()
            }
            "cover-exhausted-wrong" -> compose.onNodeWithTag("app-lock-notice").assertExists()
            "list-row-wait" -> compose.onNodeWithTag("unlock-wait").assertExists()
            "recovery-details" -> {
                compose.onNodeWithTag("recovery-details-toggle-hit", useUnmergedTree = true).performScrollTo().performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("recovery-details").performScrollTo()
            }
            "recovery-refused" -> compose.onNodeWithTag("app-lock-notice").performScrollTo().assertExists()
            "recovery-onboarding", "recovery-onboarding-320", "recovery-onboarding-refused", "recovery-onboarding-refused-320" -> {
                // Every row keeps a readable name column and its short id next to the compact Recover.
                for (id in listOf(ID_A, ID_B)) {
                    compose.onNodeWithTag("recover-$id", useUnmergedTree = true).assertExists()
                    // The row's short id line (a refusal under the row names it too).
                    compose.onAllNodesWithText(shortAccountId(id), substring = true, useUnmergedTree = true).onFirst().assertExists()
                }
                compose.onNodeWithText("Work", useUnmergedTree = true).assertWidthIsAtLeast(MIN_NAME_WIDTH)
                if (case.startsWith("recovery-onboarding-refused")) {
                    compose.onNodeWithTag("recovery-notice").performScrollTo().assertExists()
                }
            }
            "recovery-scrolled" -> compose.onNodeWithTag("recovery-details-toggle-hit", useUnmergedTree = true).performScrollTo()
            "page-wait" -> compose.onNodeWithTag("app-lock-wait").assertExists()
            "recovery-long-phrase" -> {
                compose.onNodeWithTag("recovery-phrase-entry-show", useUnmergedTree = true).performClick()
                compose.waitForIdle()
            }
            "list-row-wait" -> compose.onNodeWithTag("unlock-notice").assertExists()
            "list-row", "list-row-named" -> {
                // the way back is a top bar arrow that announces where it leads, in every orientation.
                compose.onNodeWithTag("unlock-header-back").assertContentDescriptionEquals(
                    RuntimeEnvironment.getApplication().getString(R.string.ui_back_to_accounts)
                )
            }
        }
        compose.onRoot().captureRoboImage(name)
    }

    @Composable
    private fun Frame(content: @Composable () -> Unit) {
        DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(localeTag))) {
            val long = if (case.endsWith("-320")) 640.dp else 800.dp
            val short = if (case.endsWith("-320")) 320.dp else 400.dp
            val size = if (landscape) DpSize(long, short) else DpSize(short, long)
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale)) {
                    RamfluxTheme(dark) { content() }
                }
            }
        }
    }
}
