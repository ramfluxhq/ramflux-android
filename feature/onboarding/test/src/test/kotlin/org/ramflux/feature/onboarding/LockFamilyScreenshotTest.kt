// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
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
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientResult
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.uiText
import org.ramflux.feature.onboarding.impl.R
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The lock family of UX-FIX-01 (lead decisions 17-19): the cover over the presented account, the only account's lock page
 * with "Add another account", the account list and a row's lock page, the recovery page and the cover's remove
 * confirmation, in English and Chinese, portrait and landscape.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1000dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class, ExperimentalRoborazziApi::class)
class LockFamilyScreenshotTest(private val case: String, private val localeTag: String, private val landscape: Boolean) {
    @get:Rule val compose = createComposeRule()

    companion object {
        private val CASES = listOf("cover", "page", "page-unnamed", "list", "list-row", "recovery", "cover-remove")

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}-landscape{2}")
        fun cases(): List<Array<Any>> = CASES.flatMap { case ->
            listOf("en", "zh-CN").flatMap { tag -> listOf(false, true).map { arrayOf<Any>(case, tag, it) } }
        }

        private const val ID_A = "account-AbCdEfGhIjKlMnOp"
        private const val ID_B = "account-QrStUvWxYz012345"
    }

    private val accounts = FakeAccountAccess().apply {
        listing = {
            ClientResult.Ready(
                AccountCatalog(listOf(AccountSummary(ID_A, "Work", false, "locked"), AccountSummary(ID_B, null, false, "locked")), null)
            )
        }
    }
    private val session = FakeOnboardingSession()

    /** Only the app-lock state is read by the cover; it is on and locked, with no wait and attempts left. */
    private val security = Proxy.newProxyInstance(
        AccountSecurityRepository::class.java.classLoader,
        arrayOf(AccountSecurityRepository::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "appLockState" -> ClientResult.Ready(AppLockStatus(true, 0L, AppLockState.LOCKED))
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
        val bound = if (case == "page-unnamed") ID_B else ID_A
        session.status.value = session.status.value.copy(
            appLock = if (case in setOf("cover", "page", "page-unnamed", "cover-remove")) AppLockPhase.LOCKED else AppLockPhase.OPEN,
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
        compose.setContent {
            Frame {
                when (case) {
                    "cover", "cover-remove" -> AppLockCover(lock)
                    "page", "page-unnamed" -> AppLockCover(lock, asPage = true)
                    "list" -> OnboardingScreen(onboarding, {})
                    "list-row" -> OnboardingScreen(
                        onboarding.copy(page = OnboardingPage.LOCAL_UNLOCK, unlockAccountId = ID_B, unlockFromList = true),
                        {}
                    )
                    else -> OnboardingScreen(
                        onboarding.copy(page = OnboardingPage.RECOVER, recovery = RecoveryFacts(ID_A, "f".repeat(64))),
                        {}
                    )
                }
            }
        }
        compose.waitForIdle()
        val name = "build/outputs/roborazzi/lock-family-$case-$localeTag-${if (landscape) "landscape" else "portrait"}.png"
        if (case == "cover-remove") {
            lock.requestRemove()
            compose.waitForIdle()
            captureScreenRoboImage(name)
        } else {
            compose.onRoot().captureRoboImage(name)
        }
    }

    @Composable
    private fun Frame(content: @Composable () -> Unit) {
        DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(localeTag))) {
            val size = if (landscape) DpSize(800.dp, 400.dp) else DpSize(400.dp, 800.dp)
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
                RamfluxTheme(false) { content() }
            }
        }
    }
}
