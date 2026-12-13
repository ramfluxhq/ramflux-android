// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ConversationSecurity
import org.ramflux.data.IdentityState
import org.ramflux.data.SecurityState
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.feature.chat.DirectDetailsScreen
import org.ramflux.feature.chat.DirectDetailsState
import org.ramflux.feature.mlsgroups.MlsCreateAction
import org.ramflux.feature.mlsgroups.MlsCreateScreen
import org.ramflux.feature.mlsgroups.MlsCreateUi
import org.ramflux.feature.mlsgroups.MlsInviteAction
import org.ramflux.feature.mlsgroups.MlsInviteContactUi
import org.ramflux.feature.mlsgroups.MlsInviteScreen
import org.ramflux.feature.mlsgroups.MlsInviteUi
import org.ramflux.feature.mlsgroups.MlsLinkActions
import org.ramflux.feature.mlsgroups.MlsTransferCandidateUi
import org.ramflux.feature.mlsgroups.MlsTransferScreen
import org.ramflux.feature.mlsgroups.MlsTransferUi
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MlsWave2UiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun mlsCreateUsesCheckboxContactSelector() {
        val actions = mutableListOf<MlsCreateAction>()
        compose.setContent {
            RamfluxTheme {
                MlsCreateScreen(
                    state = MlsCreateUi(
                        name = "Core",
                        contacts = persistentListOf(MlsInviteContactUi("c1", "Alice", root = "root-1", selected = false))
                    ),
                    onAction = actions::add
                )
            }
        }
        compose.onNodeWithTag("mls-create-contact-c1").performClick()
        compose.runOnIdle { assertEquals(listOf(MlsCreateAction.ToggleContact("c1")), actions) }
    }

    @Test fun mlsInviteContactPickerUsesModalSheetAndCheckbox() {
        val actions = mutableListOf<MlsInviteAction>()
        compose.setContent {
            RamfluxTheme {
                MlsInviteScreen(
                    state = MlsInviteUi(
                        canInvite = true,
                        pickerOpen = true,
                        contacts = persistentListOf(MlsInviteContactUi("c1", "Alice", root = "root-1", selected = true))
                    ),
                    onAction = actions::add,
                    links = object : MlsLinkActions {
                        override fun copy(link: String) = Unit
                        override fun share(link: String) = Unit
                        override fun paste(): String? = null
                    },
                    drawQr = {}
                )
            }
        }
        compose.onNodeWithTag("mls-invite-contacts-sheet").assertExists()
        compose.onNodeWithTag("mls-invite-contact-c1").performClick()
        compose.onNodeWithTag("mls-invite-contacts-send").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(MlsInviteAction.ToggleContact("c1"), MlsInviteAction.SendContacts),
                actions
            )
        }
    }

    @Test fun mlsTransferConfirmShowsBusyState() {
        val candidate = MlsTransferCandidateUi("anchor-1", "Bob", aiFlag = false)
        compose.setContent {
            RamfluxTheme {
                MlsTransferScreen(
                    state = MlsTransferUi(
                        candidates = persistentListOf(candidate),
                        selected = candidate,
                        transferring = true
                    ),
                    onAction = {}
                )
            }
        }
        compose.onNodeWithTag("mls-transfer-confirm-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("mls-transfer-confirm-dismiss").assertIsNotEnabled()
    }

    @Test fun directDetailsScreenRendersCardedSectionsAndActions() {
        var galleryClicks = 0
        var reviewClicks = 0
        compose.setContent {
            RamfluxTheme {
                DirectDetailsScreen(
                    state = DirectDetailsState(
                        loading = false,
                        name = "Alice",
                        muted = false,
                        peerKnown = true,
                        identity = IdentityState.CHANGED,
                        security = ConversationSecurity(
                            state = SecurityState.OK,
                            epoch = 1L,
                            peerDevices = 2,
                            anyAi = false
                        ),
                        storageBytes = 1024L
                    ),
                    onAction = {},
                    onGallery = { galleryClicks++ },
                    onReview = { reviewClicks++ },
                    onClose = {}
                )
            }
        }
        compose.onNodeWithTag("direct-details-name").assertExists()
        compose.onNodeWithTag("direct-details-mute").assertExists()
        compose.onNodeWithTag("security-section").assertExists()
        compose.onNodeWithTag("identity-review").performScrollTo().performClick()
        compose.onNodeWithTag("direct-details-gallery").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, reviewClicks)
            assertEquals(1, galleryClicks)
        }
    }
}
