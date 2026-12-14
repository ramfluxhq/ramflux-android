// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAvatarSet
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.feature.mlsgroups.MlsDissolveDialog
import org.ramflux.feature.mlsgroups.MlsInfoAction
import org.ramflux.feature.mlsgroups.MlsInfoAdminUi
import org.ramflux.feature.mlsgroups.MlsInfoScreen
import org.ramflux.feature.mlsgroups.MlsInfoUi
import org.ramflux.feature.mlsgroups.MlsInfoViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MlsInfoAvatarAndSheetTest {
    @get:Rule val compose = createComposeRule()

    private class FakeMlsRepo(
        var uploadResult: ClientResult<MlsGroupAvatarSet>,
        var clearResult: ClientResult<MlsGroupAvatarSet>,
        var prepareResult: ClientResult<String> = ClientResult.Ready("prep-1")
    ) : MlsGroupRepository by UnavailableMlsGroups {
        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
            MlsGroup(
                groupId = groupId,
                name = "Core Team",
                members = 3L,
                agents = 0L,
                approval = false,
                myRole = MlsGroupRole.OWNER,
                hostNode = null,
                hostIpVisible = false,
                push = MlsGroupPush.ALL,
                catchUp = MlsGroupCatchUp.IDLE,
                catchUpDone = 0L,
                catchUpTotal = 0L,
                privacyDelayArmed = false,
                privacySendAfter = null,
                quotaPost = null,
                quotaCommit = null,
                lastLogSeq = 1L,
                lastActivityAt = null,
                unread = 0L,
                unreadMentions = 0L,
                readLogSeq = 1L,
                lastPost = null
            )
        )

        override suspend fun prepareGroupFile(
            account: String,
            groupId: String,
            fileName: String,
            mime: String,
            bytes: ByteArray,
            width: Int?,
            height: Int?,
            animated: Boolean?,
            thumbnail: org.ramflux.data.MediaThumbnail?
        ): ClientResult<String> = prepareResult

        override suspend fun avatarSet(account: String, groupId: String, prepareId: String): ClientResult<MlsGroupAvatarSet> = uploadResult

        override suspend fun avatarClear(account: String, groupId: String): ClientResult<MlsGroupAvatarSet> = clearResult
    }

    private fun validPngBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun mlsInfoViewModelSurfacesUploadAndClearRpcErrors() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val repo = FakeMlsRepo(
            uploadResult = ClientResult.Failed(
                ClientProblem(ClientFailureKind.UNAVAILABLE, 503, ClientOutcome.REFUSED, statusName = "host_unreachable")
            ),
            clearResult = ClientResult.Failed(
                ClientProblem(ClientFailureKind.AUTHORIZATION, 403, ClientOutcome.REFUSED, statusName = "not_admin")
            )
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                withTimeout(10_000L) {
                    val session = MlsGroupSession(repo, scope)
                    val vm = MlsInfoViewModel(session)
                    vm.onAction(MlsInfoAction.Open("acc-1", "grp-1"))
                    val ready = vm.state.first { it.known && it.admin.settingsEntry }
                    assertNull(ready.avatarFailure)

                    vm.onAction(MlsInfoAction.UploadAvatar(validPngBytes()))
                    val uploadFailed = vm.state.first { !it.avatarSaving && it.avatarFailure != null }
                    assertEquals("host_unreachable", uploadFailed.avatarFailure?.code)

                    vm.onAction(MlsInfoAction.ClearAvatar)
                    val clearFailed = vm.state.first { !it.avatarSaving && it.avatarFailure?.code == "not_admin" }
                    assertNotNull(clearFailed.avatarFailure)
                }
            }
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test fun mlsInfoScreenRendersAvatarErrorTipBar() {
        compose.setContent {
            RamfluxTheme {
                MlsInfoScreen(
                    state = MlsInfoUi(
                        known = true,
                        name = "Core Team",
                        owner = true,
                        admin = MlsInfoAdminUi(settingsEntry = true),
                        avatarFailure = MlsFailure("host_unreachable")
                    ),
                    onAction = {}
                )
            }
        }
        compose.onNodeWithTag("mls-info-avatar-error").assertExists()
    }

    @Test fun mlsDissolveDialogOpensInModalSheetAndEnablesConfirmOnExactName() {
        var confirmed = false
        compose.setContent {
            RamfluxTheme {
                MlsDissolveDialog(
                    groupName = "Core Team",
                    dissolving = false,
                    onConfirm = { confirmed = true },
                    onDismiss = {}
                )
            }
        }
        compose.onNodeWithTag("mls-dissolve-sheet").assertExists()
        compose.onNodeWithTag("mls-dissolve-confirm").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Core Team")
        compose.onNodeWithTag("mls-dissolve-confirm").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(true, confirmed) }
    }
}
