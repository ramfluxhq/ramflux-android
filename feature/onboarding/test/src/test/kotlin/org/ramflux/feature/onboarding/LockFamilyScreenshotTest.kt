// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The lock family of UX-FIX-01 (lead decisions 17-19): the cover over the presented account (code form, wrong code, attempts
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
            "cover", "cover-wrong", "cover-exhausted", "cover-remove", "page", "page-unnamed", "page-exhausted", "list",
            "list-row", "list-row-named", "recovery", "recovery-details", "recovery-onboarding-refused", "recovery-cover",
            "recovery-refused"
        )

        /** The largest font scale (200 %) for the list, both lock pages and both recovery forms. */
        private val SCALED = listOf("list", "list-row", "page", "recovery", "recovery-cover")

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}-landscape{2}-dark{3}-scale{4}")
        fun cases(): List<Array<Any>> = buildList {
            for (tag in listOf("en", "zh-CN")) for (landscape in listOf(false, true)) for (dark in listOf(false, true)) {
                for (case in CASES) add(arrayOf(case, tag, landscape, dark, 1f))
                for (case in SCALED) add(arrayOf(case, tag, landscape, dark, 2f))
            }
        }

        private const val ID_A = "account-AbCdEfGhIjKlMnOp"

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
                ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "AuthFailed", check = "wrong_passphrase")
            )
        }
    }
    private val session = FakeOnboardingSession()
    private val exhausted = case.endsWith("-exhausted")

    /** Only the app-lock state is read by the cover; it is on and locked, with no wait, attempts left or used up. */
    private val security = Proxy.newProxyInstance(
        AccountSecurityRepository::class.java.classLoader,
        arrayOf(AccountSecurityRepository::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "appLockState" -> ClientResult.Ready(AppLockStatus(true, 0L, AppLockState.LOCKED, codeAttemptsExhausted = exhausted))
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
        val covered = case.startsWith("cover") || case.startsWith("page")
        val bound = if (case == "page-unnamed") ID_B else ID_A
        session.status.value = session.status.value.copy(
            appLock = if (covered) AppLockPhase.LOCKED else AppLockPhase.OPEN,
            appLockEnabled = true,
            appLockAccount = bound,
            appLockPage = case.startsWith("page")
        )
        val lock = AppLockViewModel(accounts, security, session)
        val rows = persistentListOf(
            AccountItem(ID_A, "Work", uiText(R.string.ui_locked), false),
            AccountItem(ID_B, "", uiText(R.string.ui_locked), false)
        )
        val onboarding = OnboardingState(sessionReady = true, accountsLoaded = true, nodesLoaded = true, accounts = rows)
        val recovering = onboarding.copy(page = OnboardingPage.RECOVER, recovery = RecoveryFacts(ID_A, "f".repeat(64)))
        compose.setContent {
            Frame {
                when (case) {
                    "cover", "cover-wrong", "cover-exhausted", "cover-remove" -> AppLockCover(lock)
                    "page", "page-unnamed", "page-exhausted" -> AppLockCover(lock, asPage = true)
                    "list" -> OnboardingScreen(onboarding, {})
                    "list-row", "list-row-named" -> OnboardingScreen(
                        onboarding.copy(
                            page = OnboardingPage.LOCAL_UNLOCK,
                            unlockAccountId = if (case == "list-row") ID_B else ID_A,
                            unlockFromList = true
                        ),
                        {}
                    )
                    "recovery", "recovery-details" -> OnboardingScreen(recovering, {})
                    // Onboarding's recovery after a refused phrase: core ended the ceremony, the accounts are offered again.
                    "recovery-onboarding-refused" -> OnboardingScreen(
                        onboarding.copy(page = OnboardingPage.RECOVER, notice = OnboardingNotice(uiText(R.string.app_lock_phrase_wrong))),
                        {}
                    )
                    // The cover's recovery: the form, and after a refused phrase the form again with the status line under it.
                    else -> LockRecoveryScreen(
                        ID_A,
                        "Work",
                        if (case == "recovery-refused") uiText(R.string.app_lock_phrase_wrong) else null,
                        recovering,
                        remember { RecoveryEntry() },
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
            "cover-remove" -> {
                lock.requestRemove()
                compose.waitForIdle()
                // Decision 19, row 19c: the confirmation opens with focus on Cancel, in touch mode.
                compose.onNodeWithTag("remove-cancel").assertIsFocused()
                captureScreenRoboImage(name)
                return
            }
            "cover-wrong" -> {
                lock.unlock(ErasableBuffer().apply { replace("482915".toCharArray()) })
                compose.waitForIdle()
                compose.onNodeWithTag("app-lock-notice").assertExists()
            }
            "recovery-details" -> {
                compose.onNodeWithTag("recovery-details-toggle-hit", useUnmergedTree = true).performScrollTo().performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("recovery-details").performScrollTo()
            }
            "recovery-refused", "recovery-onboarding-refused" -> {
                val tag = if (case == "recovery-refused") "app-lock-notice" else "recovery-notice"
                compose.onNodeWithTag(tag).performScrollTo().assertExists()
            }
            "list-row", "list-row-named" -> {
                // P1-3: the way back is a top bar arrow that announces where it leads, in every orientation.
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
            val size = if (landscape) DpSize(800.dp, 400.dp) else DpSize(400.dp, 800.dp)
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale)) {
                    RamfluxTheme(dark) { content() }
                }
            }
        }
    }
}
