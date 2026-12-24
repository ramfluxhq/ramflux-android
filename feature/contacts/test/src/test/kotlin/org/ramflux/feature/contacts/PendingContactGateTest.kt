// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.intl.LocaleList
import java.util.Base64
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactChange
import org.ramflux.data.ContactRequestStatus
import org.ramflux.data.ContactSummary
import org.ramflux.data.OwnContactCard
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.failureSentence
import org.ramflux.designsystem.uiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PendingContactGateTest {

    @get:Rule val compose = createComposeRule()

    private fun waitUntilMain(condition: () -> Boolean) {
        compose.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            condition()
        }
        ShadowLooper.idleMainLooper()
        compose.waitForIdle()
    }

    @Test
    fun pendingOutgoingContactShowsLocalizedPendingStatusGuardsMessageAndCallAndUnlocksOnAccept() {
        var currentState = ContactRequestStatus.PENDING
        val repo = FakeContactDirectory().apply {
            reading = {
                ClientResult.Ready(
                    listOf(
                        ContactSummary(
                            id = "link-1",
                            principal = "rfp1bob",
                            name = "Bob Outgoing",
                            verified = false,
                            root = "root-bob",
                            requestState = currentState,
                            requestId = "req-bob"
                        )
                    )
                )
            }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        var locale by mutableStateOf("en")
        val emittedEvents = mutableListOf<ContactsEvent>()

        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(locale))) {
                val state by vm.state.collectAsState()
                RamfluxTheme { ContactsScreen(state, vm::onAction, onCall = { _, _ -> }) }
            }
        }
        compose.runOnIdle {
            vm.onAction(ContactsAction.Visible(true))
        }
        waitUntilMain { vm.state.value.loaded && repo.watchers == 1 }

        // 1. Contacts list shows "Pending · Request sent" instead of "Accepted" (and localizes cleanly).
        compose.onNodeWithText("Pending · Request sent").assertExists()
        compose.onNodeWithText("Accepted").assertDoesNotExist()
        compose.runOnIdle { locale = "zh-CN" }
        compose.onNodeWithText("待处理 · 请求已发送").assertExists()
        compose.runOnIdle { locale = "en" }

        // 2. Opening Contact Detail hides active Message and Call rows and shows pending explanation notice.
        compose.onNodeWithText("Bob Outgoing").performClick()
        waitUntilMain { vm.state.value.page == ContactsPage.DETAIL }
        compose.onNodeWithTag("contacts-message").assertDoesNotExist()
        compose.onNodeWithTag("contacts-call").assertDoesNotExist()
        compose.onNodeWithText("Contact request sent. Messaging and calling unlock once this person accepts.").assertExists()

        // 3. Negative control: forcing ContactsAction.Message or ContactsAction.Call directly in ViewModel is fail-closed.
        compose.runOnIdle {
            vm.onAction(ContactsAction.Message)
            vm.onAction(ContactsAction.Call)
            assertTrue("must not resolve conversation while request_state == pending", repo.conversationRoots.isEmpty())
        }

        // 4. Positive transition control: peer accepts -> live ContactChange updates detail and unlocks Message + Call!
        currentState = ContactRequestStatus.ACCEPTED
        compose.runOnIdle {
            repo.live.tryEmit(ClientResult.Ready(ContactChange.REQUESTS))
        }
        waitUntilMain { vm.state.value.selected?.requestPending == false }
        compose.onNodeWithTag("contacts-message").assertExists()
        compose.onNodeWithTag("contacts-call").assertExists()

        var openedEvent: ContactsEvent? = null
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate)
        scope.launch {
            openedEvent = withTimeoutOrNull(2_000) { vm.events.first() }
            openedEvent?.let(emittedEvents::add)
        }
        compose.onNodeWithTag("contacts-message").performClick()
        waitUntilMain { emittedEvents.isNotEmpty() }
        assertEquals(listOf("root-bob"), repo.conversationRoots)
        assertEquals(ContactsEvent.OpenChat("a", "dm:peer"), emittedEvents.single())
    }

    @Test
    fun myCardHomeProfileStaleSurfacesLocalizedCopyAndRetryRecovers() {
        val cardJson = """{"v":3,"display_name":"Alice"}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(cardJson.toByteArray())
        val repo = FakeContactDirectory().apply {
            ownCardResult = ClientResult.Failed(
                ClientProblem(
                    kind = ClientFailureKind.FAILED,
                    code = 1,
                    outcome = ClientOutcome.REFUSED,
                    statusName = "home_profile_stale",
                    check = "home_profile_stale"
                )
            )
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        compose.setContent {
            val state by vm.state.collectAsState()
            RamfluxTheme { ContactsScreen(state, vm::onAction) }
        }
        waitUntilMain { vm.state.value.loaded }

        compose.onNodeWithTag("contacts-my-card").performClick()
        waitUntilMain { vm.state.value.myCard.failed }
        compose.onNodeWithText("Your node connection needs attention. Open Settings → Nodes to review it.").assertExists()
        compose.onNodeWithTag("my-card-retry").assertExists()

        // Tapping Retry after refresh recovers cleanly.
        repo.ownCardResult = ClientResult.Ready(
            OwnContactCard("ramflux-card:v3:$encoded", "ramflux://contact/v3/$encoded")
        )
        compose.onNodeWithTag("my-card-retry").performClick()
        waitUntilMain { !vm.state.value.myCard.failed && !vm.state.value.myCard.loading }
        assertFalse(vm.state.value.myCard.failed)
        assertNull(vm.state.value.myCard.failureMessage)

        // Verify ContactRequestPending (CamelCase and snake_case) maps to failure_contact_request_pending.
        assertEquals(
            uiText(org.ramflux.core.designsystem.R.string.failure_contact_request_pending),
            failureSentence(1, "ContactRequestPending", "ContactRequestPending")
        )
        assertEquals(
            uiText(org.ramflux.core.designsystem.R.string.failure_contact_request_pending),
            failureSentence(1, "invalid_argument", "contact_request_pending")
        )
    }
}
