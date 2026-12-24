// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.*
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.InvitationQr
import org.ramflux.feature.settings.impl.R
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
@OptIn(ExperimentalTestApi::class, ExperimentalRoborazziApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1000dp-h1200dp-mdpi")
class SettingsScreenshotTest(
    private val page: SettingsPage,
    private val dark: Boolean,
    private val locale: String,
    private val width: Int,
    private val kind: String
) {
    @get:Rule val compose = createComposeRule()
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-dark{1}-{2}-{3}-{4}")
        fun cases(): List<Array<Any>> = buildList {
            for (page in SettingsPage.entries) for (dark in listOf(false, true))
                for (locale in listOf("en", "zh-CN", "en-XA")) for (width in listOf(400, 900)) {
                    add(arrayOf(page, dark, locale, width, "populated"))
                }
            for (kind in listOf("loading", "error", "account")) for (dark in listOf(false, true))
                for (locale in listOf("en", "zh-CN", "en-XA")) for (width in listOf(400, 900)) {
                    add(arrayOf(SettingsPage.GENERAL, dark, locale, width, kind))
                    if (kind == "account") add(arrayOf(SettingsPage.DEVICES, dark, locale, width, kind))
                }
            // The pairing invitation as a QR code (a fixture token, not a real invitation).
            for (dark in listOf(false, true)) add(arrayOf(SettingsPage.PAIRING, dark, "en", 400, "invited"))
            // The removal and sign-out confirmations (the account dialog), portrait and landscape, light and dark,
            // before and after "I understand" (an account without a known name too: the person glyph on the tone of its id and
            // "Account", as on the lock pages).
            for (dark in listOf(false, true)) for (locale in listOf("en", "zh-CN")) {
                for (width in listOf(400, 900)) {
                    add(arrayOf(SettingsPage.ACCOUNT, dark, locale, width, "remove"))
                    add(arrayOf(SettingsPage.ACCOUNT, dark, locale, width, "signout"))
                }
                add(arrayOf(SettingsPage.ACCOUNT, dark, locale, 400, "remove-ack"))
                add(arrayOf(SettingsPage.ACCOUNT, dark, locale, 400, "remove-unnamed"))
                add(arrayOf(SettingsPage.ACCOUNT, dark, locale, 400, "signout-unnamed"))
                add(arrayOf(SettingsPage.GENERAL, dark, locale, 400, "unnamed"))
                // The largest font scale (200 %), portrait and landscape.
                for (width in listOf(400, 900)) {
                    add(arrayOf(SettingsPage.ACCOUNT, dark, locale, width, "remove-200"))
                    add(arrayOf(SettingsPage.ACCOUNT, dark, locale, width, "signout-200"))
                }
                // Networking recovery of a restored account, and its confirmation, at 100 % and 200 %.
                for (kind in listOf("recover-networking", "recover-networking-confirm")) for (suffix in listOf("", "-200")) {
                    add(arrayOf(SettingsPage.GENERAL, dark, locale, 400, kind + suffix))
                }
            }
        }
    }

    private val invitation = requireNotNull(InvitationQr.encode("{\"schema\":\"fixture.invitation\"}".toCharArray()))

    @Test fun screen() {
        val populated = SettingsState(
            page = page,
            accountLabel = "Work",
            selectedTheme = if (dark) "dark" else "light",
            devices = persistentListOf(
                SettingsDevice("local-device", true, "Pixel 9", isPrimary = true),
                SettingsDevice("other-device", false)
            ),
            devicesLoaded = true,
            status = SettingsStatus(
                uiText(R.string.settings_session_ready),
                uiText(R.string.settings_not_recorded),
                uiText(R.string.settings_not_recorded),
                uiText(R.string.settings_not_recorded)
            )
        )
        val state = when (kind) {
            "loading" -> SettingsState(loading = true)
            "error" -> SettingsState(problem = uiText(org.ramflux.core.designsystem.R.string.failure_generic))
            "account" -> SettingsState(page = page, accountRequired = true)
            "remove", "remove-ack", "remove-unnamed", "remove-200", "signout", "signout-unnamed", "signout-200" -> populated.copy(
                accountShortId = "AbCd EfGh",
                confirmExit = if (kind.startsWith("signout")) SettingsAccountExit.SIGN_OUT else SettingsAccountExit.REMOVE,
                exitAccountId = "account-AbCdEfGhIjKlMnOp",
                exitAccountName = if (kind.endsWith("-unnamed")) null else "Work",
                exitUnderstood = kind == "remove-ack"
            )
            "recover-networking", "recover-networking-200" -> populated.copy(networkingRecovery = true)
            "recover-networking-confirm", "recover-networking-confirm-200" ->
                populated.copy(networkingRecovery = true, confirmNetworkingRecovery = true)
            // An account without a display name: "Account" and its short id in the account row, never "Unknown".
            "unnamed" -> populated.copy(accountLabel = "", accountShortId = "AbCd EfGh")
            "invited" -> populated.copy(
                pairing = SettingsPairing(
                    step = PairingStep.INVITED,
                    invitationChunks = 1,
                    invitationModules = invitation.modules
                )
            )
            else -> populated
        }
        val dialog = kind.startsWith("remove") || kind.startsWith("signout")
        if (dialog) {
            // The confirmation is a dialog window, which reads the activity's configuration, not the override.
            if (locale == "zh-CN") RuntimeEnvironment.setQualifiers("+zh-rCN")
            if (dark) RuntimeEnvironment.setQualifiers("+night")
            RuntimeEnvironment.setQualifiers(if (width > 500) "+w900dp-h500dp" else "+w400dp-h800dp")
            if (kind.endsWith("-200")) RuntimeEnvironment.setFontScale(2f)
        }
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width.dp, 500.dp))) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(if (kind.endsWith("-200")) 2f else 1f)) {
                        RamfluxTheme(dark) { SettingsScreen(state, {}, drawInvitationQr = invitation::lend) }
                    }
                }
            }
        }
        val name = "build/outputs/roborazzi/settings-${page.name}-$dark-$locale-$width-$kind.png"
        if (dialog) {
            // Opens with focus on Cancel and the title in view; Remove stays disabled until "I understand".
            compose.waitForIdle()
            compose.onNodeWithTag("cancel-exit").assertIsFocused()
            compose.onNodeWithTag("exit-dialog-title").assertIsDisplayed()
            val confirm = compose.onNodeWithTag("confirm-exit")
            if (kind == "remove-ack" || kind.startsWith("signout")) confirm.assertIsEnabled() else confirm.assertIsNotEnabled()
            captureScreenRoboImage(name)
            return
        }
        if (kind.startsWith("recover-networking-confirm")) {
            compose.onNode(hasScrollToKeyAction()).performScrollToKey("recover-networking-confirm")
        }
        compose.onRoot().captureRoboImage(name)
    }
}
