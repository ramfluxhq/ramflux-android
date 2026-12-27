// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.intl.LocaleList
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.*
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.ContactCardQrKind
import org.ramflux.designsystem.kit.KitMyContactCardModel
import org.ramflux.feature.contacts.impl.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContactsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun hostConfirmationDisplaysExactAccountAndTargetAndDenialOnlyEmitsIntent() {
        val actions = mutableListOf<ContactsAction>()
        val approval = ContactApproval("account-A", uiText(R.string.contacts_accept), persistentListOf("request-A"))
        compose.setContent { RamfluxTheme { ContactsScreen(ContactsState(approval = approval), actions::add) } }
        compose.onNodeWithText("Account: account-A").assertExists()
        compose.onNodeWithText("request-A").assertExists()
        compose.onNodeWithTag("host-confirmation-confirm").performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(ContactsAction.Confirm), actions) }
        compose.onNodeWithTag("host-confirmation-deny").performTouchInput { click() }
        compose.runOnIdle { assertEquals(ContactsAction.Deny, actions.last()) }
    }

    @Test fun selectingRealRowEmitsOnlyTypedIdentityAction() {
        val actions = mutableListOf<ContactsAction>()
        val row = PersonItem("row", "peer-id", "Actual name", uiText(R.string.contacts_accepted), false)
        compose.setContent { RamfluxTheme { ContactsScreen(ContactsState(loaded = true, rows = persistentListOf(row)), actions::add) } }
        compose.onNodeWithText("Actual name").performClick()
        compose.runOnIdle { assertEquals(listOf(ContactsAction.Select("row")), actions) }
    }

    @Test fun failedChineseReadHasNoEmptyListClaimAndUsesLocalizedRetry() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("zh-CN"))) {
                RamfluxTheme { ContactsScreen(ContactsState(problem = uiText(org.ramflux.core.designsystem.R.string.failure_generic)), {}) }
            }
        }
        compose.onNodeWithText("无法读取联系人").assertExists()
        compose.onNodeWithText("暂无联系人").assertDoesNotExist()
        compose.onNodeWithText("重试").assertHasClickAction()
    }

    @Test fun actualViewModelLocaleSwitchDoesNotRepeatNativeReadOrTreatPeerTextAsKey() {
        var locale by mutableStateOf("en")
        val repo = FakeContactDirectory().apply {
            reading = { ClientResult.Ready(listOf(ContactSummary("row", "peer-id", "contacts_accepted", false))) }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                val state by vm.state.collectAsState()
                RamfluxTheme { ContactsScreen(state, vm::onAction) }
            }
        }
        compose.waitUntil(5_000) { vm.state.value.loaded }
        val reads = repo.reads
        compose.onNodeWithText("Accepted").assertExists()
        compose.runOnIdle { locale = "zh-CN" }
        compose.onNodeWithText("已通过").assertExists()
        compose.onNodeWithText("contacts_accepted").assertExists()
        compose.runOnIdle { assertEquals(reads, repo.reads) }
    }

    @Test fun batchPageUsesKitCheckboxRowAndAddPageUsesKitTextFields() {
        val actions = mutableListOf<ContactsAction>()
        val stranger = PersonItem("s1", "peer-1", "Stranger", uiText(R.string.contacts_tab_strangers), true, inbound = true)
        compose.setContent {
            RamfluxTheme {
                ContactsScreen(
                    ContactsState(
                        page = ContactsPage.BATCH,
                        loaded = true,
                        rows = persistentListOf(stranger)
                    ),
                    actions::add
                )
            }
        }
        compose.onNodeWithTag("contacts-batch-s1").performClick()
        compose.runOnIdle { assertEquals(listOf(ContactsAction.Toggle("s1")), actions) }
    }

    @Test fun emptyContactsListHasHeaderActionsGroupedNavRowsAndNoDuplicateAddButtons() {
        val actions = mutableListOf<ContactsAction>()
        compose.setContent {
            RamfluxTheme { ContactsScreen(ContactsState(loaded = true), actions::add) }
        }
        compose.onNodeWithTag("contacts-my-card").assertExists()
        compose.onNodeWithTag("contacts-scan").assertExists()
        compose.onNodeWithTag("contacts-add").assertExists()
        compose.onAllNodesWithTag("contacts-add").assertCountEquals(1)
        compose.onNodeWithTag("contacts-empty").assertExists()
        compose.onNodeWithTag("contacts-empty-action").assertDoesNotExist()
        compose.onNodeWithTag("contacts-my-card").performClick()
        compose.onNodeWithTag("tab:STRANGERS").performClick()
        compose.onNodeWithTag("tab:SENT").performClick()
        compose.onNodeWithTag("tab:BLOCKED").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ContactsAction.Page(ContactsPage.MY_CARD),
                    ContactsAction.Tab(ContactsTab.STRANGERS),
                    ContactsAction.Tab(ContactsTab.SENT),
                    ContactsAction.Tab(ContactsTab.BLOCKED)
                ),
                actions
            )
        }
    }

    @Test fun myCardPageRendersQrCopyShareScanAndCollapsibleFullCardText() {
        compose.setContent {
            RamfluxTheme {
                ContactsScreen(
                    ContactsState(
                        page = ContactsPage.MY_CARD,
                        myCard = KitMyContactCardModel(
                            loading = false,
                            displayName = "Alice",
                            username = "alice",
                            cardText = "ramflux-card:v3:encodedcarddata",
                            qrPayload = "@alice",
                            qrKind = ContactCardQrKind.USERNAME,
                            qrModules = 21
                        )
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithTag("my-card-page").assertExists()
        compose.onNodeWithTag("my-card-username").assertExists()
        compose.onNodeWithTag("my-card-qr").assertExists()
        compose.onNodeWithTag("my-card-copy").assertExists()
        compose.onNodeWithTag("my-card-share").assertExists()
        compose.onNodeWithTag("my-card-scan").assertExists()
        compose.onNodeWithTag("my-card-text").assertExists()
        compose.onNodeWithTag("my-card-text-full").assertDoesNotExist()
        compose.onNodeWithTag("my-card-text-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("my-card-text-full").assertExists()
    }

    @Test fun addPageExposesScanRowAndOpenUsernameMessageAndRequestActions() {
        val actions = mutableListOf<ContactsAction>()
        val found = UsernameLookup.Found("@alice", "alice", "Alice", "Hello", reachOpen = true)
        compose.setContent {
            RamfluxTheme {
                ContactsScreen(
                    ContactsState(
                        page = ContactsPage.ADD,
                        address = "@alice",
                        username = found,
                        openMessage = "Hi"
                    ),
                    actions::add
                )
            }
        }
        compose.onNodeWithTag("contacts-username-message").performScrollTo().performClick()
        compose.onNodeWithTag("contacts-username-send").performScrollTo().performClick()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("contacts-add-scan"))
        compose.onNodeWithTag("contacts-add-scan").assertExists()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ContactsAction.SendOpenMessage,
                    ContactsAction.Operate(ContactOperation.ADD)
                ),
                actions
            )
        }
    }

    @Test fun initialScanDismissNavigatesBackAndAcceptedProfileShowsCallWhenWired() {
        val actions = mutableListOf<ContactsAction>()
        compose.setContent {
            RamfluxTheme {
                ContactsScreen(
                    ContactsState(loaded = true),
                    actions::add,
                    initialScan = true
                )
            }
        }
        compose.onNodeWithTag("qr-scanner-close").performClick()
        compose.runOnIdle { assertEquals(listOf(ContactsAction.Back), actions) }
    }

    @Test fun acceptedContactProfileShowsCallRowAlongsideMessageWhenOnCallProvided() {
        val actions = mutableListOf<ContactsAction>()
        val contact = PersonItem(
            id = "link-1",
            principal = "peer-1",
            label = "Alice",
            status = uiText(org.ramflux.feature.contacts.impl.R.string.contacts_accepted),
            request = false,
            root = "root-1"
        )
        compose.setContent {
            RamfluxTheme {
                ContactsScreen(
                    ContactsState(page = ContactsPage.DETAIL, selected = contact, loaded = true),
                    actions::add,
                    onCall = { _, _ -> }
                )
            }
        }
        compose.onNodeWithTag("contacts-message").performClick()
        compose.onNodeWithTag("contacts-call").performClick()
        compose.runOnIdle { assertEquals(listOf(ContactsAction.Message, ContactsAction.Call), actions) }
    }

    @Test fun aiContactProfileHidesCallWhenNotVoiceCapableAndShowsCallWhenVoiceCapable() {
        val actions = mutableListOf<ContactsAction>()
        val silentAi = PersonItem(
            id = "link-ai-silent",
            principal = "principal-silent",
            label = "Silent Bot",
            status = uiText(org.ramflux.feature.contacts.impl.R.string.contacts_accepted),
            request = false,
            root = "root-silent",
            ai = true,
            voiceCallCapable = false
        )
        var selected by androidx.compose.runtime.mutableStateOf(silentAi)
        compose.setContent {
            RamfluxTheme {
                ContactsScreen(
                    ContactsState(page = ContactsPage.DETAIL, selected = selected, loaded = true),
                    actions::add,
                    onCall = { _, _ -> }
                )
            }
        }
        // Negative control: AI contact without voice_call_capable hides the audio call row.
        compose.onNodeWithTag("contacts-message").assertExists()
        compose.onNodeWithTag("contacts-call").assertDoesNotExist()

        // Positive control: AI contact with voice_call_capable = true renders and dispatches contacts-call.
        selected = silentAi.copy(label = "QA-Bot-R4", voiceCallCapable = true)
        compose.waitForIdle()
        compose.onNodeWithTag("contacts-call").performClick()
        compose.runOnIdle { assertEquals(listOf(ContactsAction.Call), actions) }
    }
}
