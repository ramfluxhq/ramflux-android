// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings
import android.content.Intent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.*
import org.ramflux.designsystem.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsScreenTest {
    @get:Rule val compose = createComposeRule()

    /** Settings' remove confirmation starts with focus on Cancel, in touch mode as with a keyboard. */
    @Test fun theRemoveConfirmationStartsWithFocusOnCancelInTouchMode() {
        var mode: androidx.compose.ui.input.InputMode? = null
        val state = SettingsState(
            page = SettingsPage.ACCOUNT,
            accountLabel = "Work",
            confirmExit = SettingsAccountExit.REMOVE,
            exitAccountId = "account-AbCdEfGhIjKlMnOp",
            exitAccountName = "Work"
        )
        compose.setContent {
            mode = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode
            RamfluxTheme { SettingsScreen(state, {}) }
        }
        // The confirmation is a dialog window: it opens with focus on Cancel without scrolling anything.
        compose.waitForIdle()
        assertEquals(androidx.compose.ui.input.InputMode.Touch, mode)
        compose.onNodeWithTag("cancel-exit").assertIsFocused()
    }

    @Test fun invitationShowsTheQrCodeWithATextAlternative() {
        var state by mutableStateOf(
            SettingsState(
                page = SettingsPage.PAIRING,
                accountLabel = "Alice",
                pairing = SettingsPairing(step = PairingStep.INVITED, invitationChunks = 2, invitationModules = 21)
            )
        )
        val actions = mutableListOf<SettingsAction>()
        compose.setContent {
            RamfluxTheme {
                SettingsScreen(
                    state,
                    actions::add,
                    drawInvitation = { _, block -> block("chunk".toCharArray()) },
                    drawInvitationQr = { block -> block { x, y -> (x + y) % 2 == 0 } }
                )
            }
        }
        compose.onNodeWithTag("invitation-qr").assertExists()
        compose.onNodeWithContentDescription("QR code of the one-time invitation").assertExists()
        compose.onNodeWithTag("invitation-chunk-0").assertDoesNotExist()
        compose.onNodeWithText("Show as text").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf<SettingsAction>(SettingsAction.InvitationAsText(true)), actions)
            state = state.copy(pairing = state.pairing.copy(invitationAsText = true))
        }
        compose.onNodeWithTag("invitation-qr").assertDoesNotExist()
        compose.onNodeWithTag("invitation-chunk-0").assertExists()
        compose.onNodeWithText("Show as QR code").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(SettingsAction.InvitationAsText(false), actions.last()) }
    }

    @Test fun noAccountDevicesExplainsBothLocalesAndEmitsAccountActionWithoutPrivateReads() {
        var locale by mutableStateOf("en")
        val accounts = FakeSettingsAccounts().apply { result = ClientResult.Ready(AccountCatalog(emptyList(), null)) }
        val devices = FakeDeviceDirectory()
        val status = FakeAccountStatus()
        val vm =
            SettingsViewModel(
                accounts,
                devices,
                status,
                FakeSettingsAppearance(),
                FakeSettingsSession(),
                FakeSettingsLanguage(),
                FakeAccountSecurity()
            )
        vm.onAction(SettingsAction.Page(SettingsPage.DEVICES))
        val actions = mutableListOf<SettingsAction>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                val state by vm.state.collectAsState()
                RamfluxTheme { SettingsScreen(state, actions::add) }
            }
        }
        compose.waitUntil(5_000) { vm.state.value.accountRequired }
        compose.onNodeWithText("Open an unlocked account to read its status and devices.").assertExists()
        compose.onNodeWithText("No devices were returned by the account library.").assertDoesNotExist()
        compose.onNodeWithText("Open account").performClick()
        compose.runOnIdle { locale = "zh-CN" }
        compose.onNodeWithText("请打开已解锁的账户以查看状态和设备。").assertExists()
        compose.onNodeWithText("账户组件未返回任何设备。").assertDoesNotExist()
        compose.onNodeWithText("打开账户").performClick()
        compose.runOnIdle {
            assertEquals(listOf(SettingsAction.OpenAccount, SettingsAction.OpenAccount), actions)
            assertEquals(0, devices.reads)
            assertEquals(0, status.reads)
        }
    }

    /** Glossary rule 3: the Recover networking row shows only when offered, and opens a confirmation before anything starts. */
    @Test fun recoverNetworkingRowShowsOnlyWhenOfferedAndConfirmsFirst() {
        val actions = mutableListOf<SettingsAction>()
        var state by mutableStateOf(SettingsState(accountLabel = "Work"))
        compose.setContent { RamfluxTheme { SettingsScreen(state, { actions.add(it) }) } }
        compose.onNodeWithTag("recover-networking").assertDoesNotExist()
        state = state.copy(networkingRecovery = true)
        compose.onNodeWithTag("recover-networking").performClick()
        compose.runOnIdle { assertEquals(listOf<SettingsAction>(SettingsAction.RecoverNetworking), actions) }
        state = state.copy(confirmNetworkingRecovery = true)
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("recover-networking-confirm")
        compose.onNodeWithTag("recover-networking-continue").performClick()
        compose.onNodeWithTag("recover-networking-dismiss").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(SettingsAction.RecoverNetworking, SettingsAction.ConfirmRecoverNetworking, SettingsAction.DismissRecoverNetworking),
                actions
            )
        }
    }

    @Test fun themeRowsEmitTypedIntentAndFollowSystemIsSelected() {
        val actions = mutableListOf<SettingsAction>()
        compose.setContent { RamfluxTheme { SettingsScreen(SettingsState(page = SettingsPage.APPEARANCE), { actions.add(it) }) } }
        compose.onNodeWithTag("theme:system").assertIsSelected()
        compose.onNodeWithTag("theme:dark").performClick()
        compose.runOnIdle { assertEquals(listOf(SettingsAction.Theme("dark")), actions) }
    }

    @Test fun failedDeviceReadDoesNotShowEmptySuccessAndChineseLabelsRemainLocalized() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("zh-CN"))) {
                RamfluxTheme {
                    SettingsScreen(
                        SettingsState(
                            page = SettingsPage.DEVICES,
                            deviceProblem = uiText(org.ramflux.feature.settings.impl.R.string.settings_error)
                        ),
                        {}
                    )
                }
            }
        }
        compose.onNodeWithText("无法继续").assertExists()
        compose.onNodeWithText("账户组件未返回任何设备。").assertDoesNotExist()
    }

    @Test fun localeSwitchChangesThemeLabelsWithoutBusinessActions() {
        var locale by mutableStateOf("en")
        var actions = 0
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                RamfluxTheme { SettingsScreen(SettingsState(page = SettingsPage.APPEARANCE), { actions++ }) }
            }
        }
        // "Follow system" is both the language row's value and the first theme choice; check the theme choice.
        compose.onNodeWithTag("theme:system").assertTextContains("Follow system")
        compose.runOnIdle { locale = "zh-CN" }
        compose.onNodeWithTag("theme:system").assertTextContains("跟随系统")
        compose.onNodeWithText("深色").assertExists()
        compose.runOnIdle { assertEquals(0, actions) }
    }

    @Test fun loadedSettingsRefreshDoesNotShowLoadingBanner() {
        var state by mutableStateOf(SettingsState(loading = true, accountLabel = null))
        compose.setContent { RamfluxTheme { SettingsScreen(state, {}) } }
        compose.onNodeWithText("Reading account state…").assertExists()
        compose.runOnIdle { state = SettingsState(loading = true, accountLabel = "Work") }
        compose.onNodeWithText("Reading account state…").assertDoesNotExist()
        compose.onNodeWithTag("settings-own-avatar", useUnmergedTree = true).assertExists()
    }

    @Test fun pairingPrimaryFlowShowsScannerPromptErrorAndShowQrInsteadFallback() {
        var locale by mutableStateOf("en")
        var state by mutableStateOf(
            SettingsState(
                page = SettingsPage.PAIRING,
                accountLabel = "Alice",
                pairing = SettingsPairing(step = PairingStep.IDLE)
            )
        )
        val actions = mutableListOf<SettingsAction>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                RamfluxTheme { SettingsScreen(state, actions::add) }
            }
        }
        compose.onNodeWithTag("pairing-scan-prompt").assertTextEquals("Scan the QR code shown on your computer")
        compose.onNodeWithTag("pairing-camera-permission").assertExists()
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("pairing-start")
        compose.onNodeWithTag("pairing-start").assertTextContains("Show QR code instead").performClick()
        compose.runOnIdle {
            assertEquals(listOf<SettingsAction>(SettingsAction.StartPairing), actions)
            state = state.copy(
                pairing = state.pairing.copy(
                    problem = uiText(org.ramflux.feature.settings.impl.R.string.settings_pairing_node_mismatch)
                )
            )
        }
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("pairing-error")
        compose.onNodeWithTag("pairing-error").assertExists()
        compose.onNodeWithText(
            "The other device is using a different server. Switch it to this account's node and scan again."
        ).assertExists()
        compose.runOnIdle { locale = "zh-CN" }
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("pairing-scan-header")
        compose.onNodeWithTag("pairing-scan-prompt").assertTextEquals("扫描电脑屏幕上显示的二维码")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("pairing-start")
        compose.onNodeWithTag("pairing-start").assertTextContains("改用本机出示二维码")

        compose.runOnIdle {
            locale = "en"
            state = state.copy(
                pairing = SettingsPairing(step = PairingStep.ENDED, ended = PairingEnd.CANCELLED)
            )
        }
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("pairing-scan-again")
        compose.onNodeWithTag("pairing-scan-again").performClick()
        compose.runOnIdle {
            assertEquals(SettingsAction.RestartPairingScan, actions.last())
        }
    }

    @Test fun aboutSectionShowsLocalizedLegalAndSupportLinksAndOpensActionView() {
        var locale by mutableStateOf("en")
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                RamfluxTheme {
                    SettingsScreen(
                        SettingsState(page = SettingsPage.DIAGNOSTICS, accountLabel = "Alice"),
                        {}
                    )
                }
            }
        }
        compose.onNodeWithTag("about-privacy-policy").assertTextContains("Privacy Policy")
        compose.onNodeWithTag("about-terms-of-use").assertTextContains("Terms of Use")
        compose.onNodeWithTag("about-support").assertTextContains("Support")

        val shadowApp = org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication())
        compose.onNodeWithTag("about-privacy-policy").performClick()
        val privacyIntent = shadowApp.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, privacyIntent.action)
        assertEquals("https://ramflux.org/privacy", privacyIntent.dataString)

        compose.onNodeWithTag("about-terms-of-use").performClick()
        val termsIntent = shadowApp.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, termsIntent.action)
        assertEquals("https://ramflux.org/terms", termsIntent.dataString)

        compose.onNodeWithTag("about-support").performClick()
        val supportIntent = shadowApp.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, supportIntent.action)
        assertEquals("https://ramflux.org/support", supportIntent.dataString)

        compose.runOnIdle { locale = "zh-CN" }
        compose.onNodeWithTag("about-privacy-policy").assertTextContains("隐私政策")
        compose.onNodeWithTag("about-terms-of-use").assertTextContains("使用条款")
        compose.onNodeWithTag("about-support").assertTextContains("支持")
    }

    @Test fun diagnosticsExportButtonEmitsActionAndShowsLocalizedSavedOrErrorFeedback() {
        var locale by mutableStateOf("en")
        var state by mutableStateOf(SettingsState(page = SettingsPage.DIAGNOSTICS, accountLabel = "Alice"))
        val actions = mutableListOf<SettingsAction>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                RamfluxTheme { SettingsScreen(state, actions::add) }
            }
        }

        compose.onNodeWithTag("diagnostics-export").assertTextContains("Export sanitized diagnostics").performClick()
        compose.runOnIdle {
            assertEquals(listOf<SettingsAction>(SettingsAction.ExportDiagnostics), actions)
            state = state.copy(diagnosticsExport = SettingsDiagnosticsExport(saved = true))
        }
        compose.onNodeWithTag("diagnostics-export-saved").assertExists()
        compose.onNodeWithText("Sanitized diagnostics saved.").assertExists()

        compose.runOnIdle { locale = "zh-CN" }
        compose.onNodeWithTag("diagnostics-export").assertTextContains("导出脱敏诊断信息")
        compose.onNodeWithTag("diagnostics-export-saved").assertExists()
        compose.onNodeWithText("已保存脱敏诊断信息。").assertExists()

        compose.runOnIdle {
            locale = "en"
            state = state.copy(
                diagnosticsExport = SettingsDiagnosticsExport(
                    problem = uiText(org.ramflux.feature.settings.impl.R.string.settings_diagnostics_export_failed)
                )
            )
        }
        compose.onNodeWithTag("diagnostics-export-saved").assertDoesNotExist()
        compose.onNodeWithTag("diagnostics-export-error").assertExists()
        compose.onNodeWithText("Could not save the diagnostics file.").assertExists()
    }

    @Test fun accountSecurityRowOpensAccountWhenRequiredAndStaysDisabledWhenClosed() {
        val actions = mutableListOf<SettingsAction>()
        var state by mutableStateOf(SettingsState(accountLabel = null, accountRequired = true))
        compose.setContent { RamfluxTheme { SettingsScreen(state, actions::add) } }
        compose.onNodeWithTag("account-security").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf<SettingsAction>(SettingsAction.OpenAccount), actions) }

        // Negative control: when neither open nor accountRequired (e.g. closed/loading), row stays disabled.
        compose.runOnIdle { state = SettingsState(accountLabel = null, accountRequired = false) }
        compose.onNodeWithTag("account-security").assertIsNotEnabled()
    }

    @Test fun diagnosticsNeverShowsBlockingLoadingBannerAndShowsAccountCardWhenRequired() {
        var state by mutableStateOf(SettingsState(page = SettingsPage.DIAGNOSTICS, loading = true, accountLabel = null))
        compose.setContent { RamfluxTheme { SettingsScreen(state, {}) } }
        compose.onNodeWithText("Reading account state…").assertDoesNotExist()
        compose.onNodeWithTag("diagnostics-export").assertExists()
        compose.onNodeWithTag("about-version").assertExists()

        compose.runOnIdle {
            state = SettingsState(page = SettingsPage.DIAGNOSTICS, loading = false, accountLabel = null, accountRequired = true)
        }
        compose.onNodeWithText("Open account").assertExists()
    }

    @Test fun pairingCompareRendersUnifiedSasTilesWithCombinedAccessibilityDescription() {
        val state = SettingsState(
            page = SettingsPage.PAIRING,
            accountLabel = "Alice",
            pairing = SettingsPairing(
                step = PairingStep.COMPARE,
                emoji = kotlinx.collections.immutable.persistentListOf(43, 0, 63, 1, 2, 3, 4)
            )
        )
        compose.setContent { RamfluxTheme { SettingsScreen(state, {}) } }
        compose.onNodeWithTag("pairing-sas-0").assertContentDescriptionEquals("Pencil, 44")
        compose.onNodeWithTag("pairing-sas-1").assertContentDescriptionEquals("Dog, 1")
        compose.onNodeWithTag("pairing-sas-2").assertContentDescriptionEquals("Pin, 64")
        // Negative control: detached index strip and split-digit TalkBack readout must not exist.
        compose.onNodeWithTag("pairing-emoji-index").assertDoesNotExist()
        compose.onNodeWithContentDescription("4 4").assertDoesNotExist()
    }

    @Test fun devicesScreenHidesRawDeviceIdsAndShowsRevokeOnlyWhenLocalDeviceIsPrimary() {
        var locale by mutableStateOf("en")
        val localPrimaryId = "dev-local-primary-991"
        val remotePrimaryId = "dev-primary-opaque-111"
        val unlabeledSiblingId = "dev-sibling-unlabeled-222"
        val labeledSiblingId = "dev-sibling-named-333"
        val blankLabelPrimaryId = "dev-primary-blank-444"
        val actions = mutableListOf<SettingsAction>()
        var state by mutableStateOf(
            SettingsState(
                page = SettingsPage.DEVICES,
                accountLabel = "Alice",
                devicesLoaded = true,
                devices = kotlinx.collections.immutable.persistentListOf(
                    SettingsDevice(localPrimaryId, local = true, label = null, isPrimary = true),
                    SettingsDevice(remotePrimaryId, local = false, label = null, isPrimary = true),
                    SettingsDevice(unlabeledSiblingId, local = false, label = null, isPrimary = false),
                    SettingsDevice(labeledSiblingId, local = false, label = "Mac Workstation", isPrimary = false),
                    SettingsDevice(blankLabelPrimaryId, local = false, label = "   ", isPrimary = true)
                )
            )
        )
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                RamfluxTheme { SettingsScreen(state, actions::add) }
            }
        }

        // Negative controls: opaque device IDs must never appear as displayed text on Settings -> Devices.
        listOf(localPrimaryId, remotePrimaryId, unlabeledSiblingId, labeledSiblingId, blankLabelPrimaryId).forEach { rawId ->
            compose.onNodeWithText(rawId, substring = true).assertDoesNotExist()
        }

        // Positive controls: avatar initials come from display titles (never raw device IDs), role fallbacks do not duplicate title + value, and real labels stay visible.
        compose.onNodeWithTag(localPrimaryId).assertTextEquals("T", "This device (Primary)")
        compose.onNodeWithTag(remotePrimaryId).assertTextEquals("P", "Primary device")
        compose.onNodeWithTag(blankLabelPrimaryId).assertTextEquals("P", "Primary device")
        compose.onNodeWithTag(unlabeledSiblingId).assertTextEquals("O", "Other device")
        compose.onNodeWithTag(labeledSiblingId).assertTextEquals(
            "M",
            Bidi.isolate("Mac Workstation", UntrustedKind.Name),
            "Other device"
        )

        // Negative controls: Revoke button must NOT render for local or remote Primary devices even when local is Primary.
        compose.onNodeWithTag("revoke-$localPrimaryId").assertDoesNotExist()
        compose.onNodeWithTag("revoke-$remotePrimaryId").assertDoesNotExist()
        compose.onNodeWithTag("revoke-$blankLabelPrimaryId").assertDoesNotExist()

        // Positive controls: when local IS Primary, non-local non-primary siblings show Revoke and emit Revoke(id).
        compose.onNodeWithTag("revoke-$unlabeledSiblingId").assertExists().performClick()
        compose.onNodeWithTag("revoke-$labeledSiblingId").assertExists().performClick()
        compose.runOnIdle {
            assertEquals(
                listOf<SettingsAction>(
                    SettingsAction.Revoke(unlabeledSiblingId),
                    SettingsAction.Revoke(labeledSiblingId)
                ),
                actions
            )
            // Inline revoke confirmation must also show human labels, never raw device IDs.
            state = state.copy(confirmRevoke = unlabeledSiblingId)
        }
        compose.onNodeWithTag("revoke-device-label").assertTextEquals("Other device")
        compose.onNodeWithText(unlabeledSiblingId, substring = true).assertDoesNotExist()

        compose.runOnIdle { state = state.copy(confirmRevoke = labeledSiblingId) }
        compose.onNodeWithTag("revoke-device-label").assertTextEquals(Bidi.isolate("Mac Workstation", UntrustedKind.Name))
        compose.onNodeWithText(labeledSiblingId, substring = true).assertDoesNotExist()

        // Verify localized Chinese labels and avatar initials with zero raw ID leakage.
        compose.runOnIdle {
            locale = "zh-CN"
            state = state.copy(confirmRevoke = null)
        }
        compose.onNodeWithTag(localPrimaryId).assertTextEquals("此", "此设备（主设备）")
        compose.onNodeWithTag(remotePrimaryId).assertTextEquals("主", "主设备")
        compose.onNodeWithTag(unlabeledSiblingId).assertTextEquals("其", "其他设备")
        compose.onNodeWithTag("revoke-$remotePrimaryId").assertDoesNotExist()
        compose.onNodeWithTag("revoke-$unlabeledSiblingId").assertTextEquals("撤销")
    }

    @Test fun secondaryDeviceHidesAllRevokeButtonsAndConfirmationCardOnDevicesScreen() {
        val localSecondaryId = "dev-local-secondary-1"
        val remotePrimaryId = "dev-remote-primary-2"
        val remoteSiblingId = "dev-remote-sibling-3"
        val state = SettingsState(
            page = SettingsPage.DEVICES,
            accountLabel = "Alice",
            devicesLoaded = true,
            confirmRevoke = remoteSiblingId,
            devices = kotlinx.collections.immutable.persistentListOf(
                SettingsDevice(localSecondaryId, local = true, label = null, isPrimary = false),
                SettingsDevice(remotePrimaryId, local = false, label = "iPhone", isPrimary = true),
                SettingsDevice(remoteSiblingId, local = false, label = "Mac Workstation", isPrimary = false)
            )
        )
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("en"))) {
                RamfluxTheme { SettingsScreen(state, {}) }
            }
        }

        compose.onNodeWithTag(localSecondaryId).assertTextEquals("T", "This device")
        // Negative controls: when the local device is NOT primary, zero rows show Revoke and confirmation does not render.
        compose.onNodeWithTag("revoke-$localSecondaryId").assertDoesNotExist()
        compose.onNodeWithTag("revoke-$remotePrimaryId").assertDoesNotExist()
        compose.onNodeWithTag("revoke-$remoteSiblingId").assertDoesNotExist()
        compose.onNodeWithTag("confirm-revoke").assertDoesNotExist()
        compose.onNodeWithText("Revoke").assertDoesNotExist()
    }

    @Test fun pairingErrorScrollsIntoViewAboveTheFoldOnReviewAndCompare() {
        var state by mutableStateOf(
            SettingsState(
                page = SettingsPage.PAIRING,
                accountLabel = "Alice",
                pairing = SettingsPairing(
                    step = PairingStep.REVIEW,
                    peerName = "Desktop",
                    peerDevice = "device-01",
                    capabilities = kotlinx.collections.immutable.persistentListOf("message", "sync"),
                    confirmApprove = true
                )
            )
        )
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(400.dp, 500.dp))) {
                RamfluxTheme { SettingsScreen(state, {}) }
            }
        }
        // Scroll down to the confirmation button, then report an approval refusal on the same step.
        compose.onNodeWithTag("pairing-confirm-approve").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            state = state.copy(
                pairing = state.pairing.copy(
                    confirmApprove = false,
                    problem = uiText(org.ramflux.core.designsystem.R.string.failure_generic)
                )
            )
        }
        compose.onNodeWithTag("pairing-error").assertIsDisplayed()

        // Compare step also renders pairing errors visibly at the top above the fold.
        compose.runOnIdle {
            state = state.copy(
                pairing = SettingsPairing(
                    step = PairingStep.COMPARE,
                    emoji = kotlinx.collections.immutable.persistentListOf(0, 1, 2, 3, 4, 5, 63),
                    problem = uiText(org.ramflux.feature.settings.impl.R.string.settings_pairing_head_changed)
                )
            )
        }
        compose.onNodeWithTag("pairing-error").assertIsDisplayed()
    }

    @Test fun linkDeviceRowIsEnabledOnPrimaryAndDisabledWithLocalizedGuidanceOnSecondaryDevice() {
        var locale by mutableStateOf("en")
        val actions = mutableListOf<SettingsAction>()
        var state by mutableStateOf(
            SettingsState(
                page = SettingsPage.DEVICES,
                accountLabel = "Alice",
                devicesLoaded = true,
                devices = kotlinx.collections.immutable.persistentListOf(
                    SettingsDevice("dev-local-primary", local = true, label = "Primary Phone", isPrimary = true)
                ),
                accountDelete = SettingsAccountDelete(capabilityLoaded = true, localDeviceIsPrimary = true)
            )
        )
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                RamfluxTheme { SettingsScreen(state, actions::add) }
            }
        }

        // Positive control: primary local device enables link-device with inviter guidance and navigates to PAIRING on tap.
        compose.onNodeWithTag("link-device")
            .assertExists()
            .assertIsEnabled()
            .assertTextContains("Link a new device")
            .assertTextContains("This phone invites and approves it")
            .performClick()
        compose.runOnIdle {
            assertEquals(listOf<SettingsAction>(SettingsAction.Page(SettingsPage.PAIRING)), actions)
            actions.clear()
            locale = "zh-CN"
        }
        compose.onNodeWithTag("link-device")
            .assertIsEnabled()
            .assertTextContains("关联新设备")
            .assertTextContains("由此手机邀请并批准")

        // Negative control 1: secondary local device (from device directory) keeps row visible, disabled, localized, and inert.
        compose.runOnIdle {
            locale = "en"
            state = SettingsState(
                page = SettingsPage.DEVICES,
                accountLabel = "Alice",
                devicesLoaded = true,
                devices = kotlinx.collections.immutable.persistentListOf(
                    SettingsDevice("dev-local-secondary", local = true, label = "OPPO", isPrimary = false),
                    SettingsDevice("dev-remote-primary", local = false, label = "iPhone", isPrimary = true)
                )
            )
        }
        compose.onNodeWithTag("link-device")
            .assertExists()
            .assertIsNotEnabled()
            .assertTextContains("Link a new device")
            .assertTextContains("New devices are linked from your primary device.")
            .performClick()
        compose.onNodeWithText("This phone invites and approves it").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(actions.isEmpty())
            locale = "zh-CN"
        }
        compose.onNodeWithTag("link-device")
            .assertExists()
            .assertIsNotEnabled()
            .assertTextContains("关联新设备")
            .assertTextContains("新设备需要从主设备发起关联。")
            .performClick()
        compose.onNodeWithText("由此手机邀请并批准").assertDoesNotExist()
        compose.runOnIdle { assertTrue(actions.isEmpty()) }

        // Negative control 2: secondary local device known from account capability even before/without device rows.
        compose.runOnIdle {
            locale = "en"
            state = SettingsState(
                page = SettingsPage.DEVICES,
                accountLabel = "Alice",
                devicesLoaded = false,
                accountDelete = SettingsAccountDelete(capabilityLoaded = true, localDeviceIsPrimary = false)
            )
        }
        compose.onNodeWithTag("link-device")
            .assertExists()
            .assertIsNotEnabled()
            .assertTextContains("New devices are linked from your primary device.")
            .performClick()
        compose.runOnIdle {
            assertTrue(actions.isEmpty())
            locale = "zh-CN"
        }
        compose.onNodeWithTag("link-device")
            .assertExists()
            .assertIsNotEnabled()
            .assertTextContains("新设备需要从主设备发起关联。")
            .performClick()
        compose.runOnIdle { assertTrue(actions.isEmpty()) }
    }

    @Config(qualifiers = "w400dp-h900dp-mdpi")
    @Test
    fun settingsProfileAvatarStaysUnclippedAfterLoadingTransitionAndChangeActionIsCompact() {
        val actions = mutableListOf<SettingsAction>()
        var state by mutableStateOf(SettingsState(loading = false, accountLabel = null))
        var dark by mutableStateOf(false)
        var scale by mutableStateOf(1f)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale)) {
                RamfluxTheme(dark = dark) { SettingsScreen(state, actions::add) }
            }
        }
        // Reproduce the exact startup transition that previously caused LazyColumn scroll-offset clipping:
        // initial default -> loading=true (inserts loading item) -> loaded with accountLabel (inserts profile header).
        compose.waitForIdle()
        compose.runOnIdle { state = SettingsState(loading = true, accountLabel = null) }
        compose.waitForIdle()
        compose.runOnIdle {
            state = SettingsState(
                loading = false,
                accountLabel = "QA-iOS-H1",
                accountShortId = "e025 80b2"
            )
        }
        compose.waitForIdle()

        fun assertProfileHeaderHealthy(contextLabel: String) {
            val header = compose.onNodeWithTag("settings-header", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val avatar = compose.onNodeWithTag("settings-own-avatar", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val card = compose.onNodeWithTag("settings-profile-header", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val changePill = compose.onNodeWithTag("settings-avatar-change", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

            assertTrue(
                "$contextLabel: avatar top (${avatar.top}) must sit cleanly below header bottom (${header.bottom})",
                avatar.top >= header.bottom + 12f
            )
            compose.onNodeWithTag("settings-own-avatar", useUnmergedTree = true).assertHeightIsEqualTo(56.dp)
            assertTrue(
                "$contextLabel: change-avatar pill width (${changePill.width}) must stay compact (< 75% of card ${card.width})",
                changePill.width < card.width * 0.75f
            )
        }

        assertProfileHeaderHealthy("light-1x")
        compose.onNodeWithTag("settings-avatar-change", useUnmergedTree = true).performClick()
        compose.runOnIdle {
            assertEquals(listOf<SettingsAction>(SettingsAction.PickAvatar), actions)
            dark = true
        }
        compose.waitForIdle()
        assertProfileHeaderHealthy("dark-1x")

        compose.runOnIdle {
            dark = false
            scale = 2f
        }
        compose.waitForIdle()
        val header2x = compose.onNodeWithTag("settings-header", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val avatar2x = compose.onNodeWithTag("settings-own-avatar", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "2x font scale: avatar top (${avatar2x.top}) stays below header bottom (${header2x.bottom})",
            avatar2x.top >= header2x.bottom + 12f
        )
        compose.onNodeWithTag("settings-avatar-change", useUnmergedTree = true).assertIsDisplayed()
    }
}
