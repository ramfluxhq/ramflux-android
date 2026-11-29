// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.groups
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.intl.LocaleList
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsReadOnly
import org.ramflux.data.MlsRequestPhase
import org.ramflux.designsystem.*
import org.ramflux.feature.groups.impl.R
import org.ramflux.feature.mlsgroups.MlsInfoScreen
import org.ramflux.feature.mlsgroups.MlsInfoUi
import org.ramflux.feature.mlsgroups.MlsRequestRowUi
import org.ramflux.feature.mlsgroups.MlsRequestsScreen
import org.ramflux.feature.mlsgroups.MlsRequestsUi
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GroupsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aRemovedOrBannedMemberHasNoMembersEntryOnGroupInfo() {
        var state by mutableStateOf(MlsInfoUi(known = true, name = "Design"))
        compose.setContent { RamfluxTheme { MlsInfoScreen(state, {}) } }
        compose.onNodeWithTag("mls-info-members-entry", useUnmergedTree = true).assertExists()
        for (removal in listOf(MlsReadOnly.REMOVED, MlsReadOnly.BANNED)) {
            state = MlsInfoUi(known = true, name = "Design", readOnly = true, removal = removal)
            compose.waitForIdle()
            compose.onNodeWithTag("mls-info-members-entry", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("mls-removal-notice", useUnmergedTree = true).assertExists()
        }
    }

    @Test fun aPaceSaysWhyOnEveryGreyedApproveAndAShortWaitHasNoClockTime() {
        fun row(id: String, failure: MlsFailure?) =
            MlsRequestRowUi(id, id, false, null, null, MlsRequestPhase.IDLE, failure, expired = false)
        val soon = System.currentTimeMillis() + 30_000L
        var state by mutableStateOf(
            MlsRequestsUi(
                rows = persistentListOf(row("Dana", MlsFailure("paced", soon)), row("Eve", null)),
                loaded = true,
                paced = true,
                pacedUntil = soon
            )
        )
        compose.setContent { RamfluxTheme { MlsRequestsScreen(state, {}) } }
        val later = "You're making changes too quickly. Try again in a moment."
        // Dana's row says why her approval was refused; the page line says why Eve's Approve is greyed too.
        compose.onNodeWithTag("mls-request-error-0", useUnmergedTree = true).assertTextEquals(later)
        compose.onNodeWithTag("mls-requests-paced", useUnmergedTree = true).assertTextEquals(later)
        // Only the refused row is held: its own line is enough.
        state = state.copy(rows = persistentListOf(row("Dana", MlsFailure("paced", soon))))
        compose.waitForIdle()
        compose.onNodeWithTag("mls-requests-paced", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun rowsAndHostConfirmationOnlyEmitTypedActions() {
        val actions = mutableListOf<GroupsAction>()
        val facts = GroupFacts(uiText(R.string.groups_create), persistentListOf(UiText.Data("account-A"), UiText.Data("group-A")))
        compose.setContent { RamfluxTheme { GroupsScreen(GroupsState(confirmation = facts), actions::add) } }
        compose.onNodeWithText("account-A").assertExists()
        compose.onNodeWithText("group-A").assertExists()
        compose.onNodeWithTag("host-confirmation-confirm").performTouchInput { click() }
        compose.onNodeWithTag("host-confirmation-deny").performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(GroupsAction.Confirm, GroupsAction.Deny), actions) }
    }

    @Test fun chineseHostConfirmationStartsOnDenyWithLocalizedActionSummary() {
        val facts = GroupFacts(uiText(R.string.groups_create), persistentListOf(UiText.Data("account"), UiText.Data("group")))
        compose.setContent { AppLanguageProvider("zh-CN") { RamfluxTheme { GroupsScreen(GroupsState(confirmation = facts), {}) } } }
        compose.waitForIdle()
        compose.runOnIdle {
            val root = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog()).window?.decorView
            val deny = requireNotNull(root?.findViewWithTag<android.widget.Button>("host-confirmation-deny"))
            val confirm = requireNotNull(root?.findViewWithTag<android.widget.Button>("host-confirmation-confirm"))
            assertTrue(deny.isFocused)
            assertEquals("确认：创建群组", confirm.contentDescription.toString())
        }
    }

    @Test fun chineseFailureIsNotAnEmptyGroupSuccess() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("zh-CN"))) {
                RamfluxTheme { GroupsScreen(GroupsState(problem = uiText(R.string.groups_error_code, UiText.Number(8))), {}) }
            }
        }
        compose.onNodeWithText("无法继续").assertExists()
        compose.onNodeWithText("还没有群组").assertDoesNotExist()
    }

    @Test fun actualViewModelLocaleChangeDoesNotRefetchAndPeerNamesAreNeverKeys() {
        var locale by mutableStateOf("en")
        val repo = FakeGroups().apply {
            listing = { org.ramflux.data.ClientResult.Ready(listOf(groupDetail().group.copy(name = "groups_title"))) }
        }
        val vm = GroupsViewModel(repo, FakeGroupContacts(), FakeGroupAccounts(), FakeGroupSession())
        vm.onAction(GroupsAction.Visible(true))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                val state by vm.state.collectAsState()
                RamfluxTheme { GroupsScreen(state, vm::onAction) }
            }
        }
        compose.waitUntil(5_000) { vm.state.value.loaded }
        val reads = repo.reads
        compose.runOnIdle { locale = "zh-CN" }
        compose.onNodeWithText("创建群组").assertExists()
        compose.onNodeWithText("groups_title").assertExists()
        compose.runOnIdle { assertEquals(reads, repo.reads) }
        vm.onAction(GroupsAction.Visible(false))
    }
}
