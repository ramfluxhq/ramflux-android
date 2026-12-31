// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.MediaThumbnail
import org.ramflux.data.MlsDescriptionError
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAvatar
import org.ramflux.data.MlsGroupAvatarFile
import org.ramflux.data.MlsGroupAvatarSet
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupCommit
import org.ramflux.data.MlsGroupCreated
import org.ramflux.data.MlsGroupInvite
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPending
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class MlsGroupAvatarAndDescriptionUiTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var sessionScope: CoroutineScope

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        sessionScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        sessionScope.cancel()
        Dispatchers.resetMain()
    }

    private fun solidPngBytes(color: Int, sizePx: Int = 128): ByteArray {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            eraseColor(color)
        }
        return try {
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    private class FakeGroupRepo(
        initialRole: MlsGroupRole = MlsGroupRole.OWNER,
        initialDescription: String = "",
        val fixedAvatarFile: File? = null
    ) : MlsGroupRepository by UnavailableMlsGroups {
        var group = MlsGroup(
            groupId = "g1",
            name = "Core Architecture",
            members = 5L,
            agents = 1L,
            approval = true,
            myRole = initialRole,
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
            lastLogSeq = 10L,
            lastActivityAt = 1_700_000_000L,
            unread = 0L,
            unreadMentions = 0L,
            readLogSeq = 10L,
            lastPost = null,
            description = initialDescription
        )

        var avatarRevision = 0
        var avatarGetCalls = 0
        val createdCalls = mutableListOf<Triple<String, Boolean, String>>()
        val descriptionSetCalls = mutableListOf<String>()

        override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> =
            ClientResult.Ready(MlsGroupPage(listOf(group), null))

        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(group)

        override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> = ClientResult.Ready(emptyList())

        override suspend fun create(account: String, name: String, approval: Boolean): ClientResult<MlsGroupCreated> =
            create(account, name, approval, "")

        override suspend fun create(account: String, name: String, approval: Boolean, description: String): ClientResult<MlsGroupCreated> {
            createdCalls += Triple(name, approval, description)
            val invite = MlsGroupInvite("inv-1", "ramflux://group/join?l=abc", 100L, 100L, null, false)
            return ClientResult.Ready(MlsGroupCreated("g-new", invite))
        }

        override suspend fun setDescription(account: String, groupId: String, description: String): ClientResult<MlsGroupCommit> {
            descriptionSetCalls += description
            group = group.copy(description = description, lastLogSeq = group.lastLogSeq + 1L)
            return ClientResult.Ready(MlsGroupCommit(group.lastLogSeq))
        }

        override suspend fun prepareGroupFile(
            account: String,
            groupId: String,
            fileName: String,
            mime: String,
            bytes: ByteArray,
            width: Int?,
            height: Int?,
            animated: Boolean?,
            thumbnail: MediaThumbnail?
        ): ClientResult<String> {
            fixedAvatarFile?.let { file ->
                val frozenMtime = file.lastModified()
                FileOutputStream(file).use { it.write(bytes) }
                if (frozenMtime > 0L) file.setLastModified(frozenMtime)
            }
            return ClientResult.Ready("prep-${avatarRevision + 1}")
        }

        override suspend fun avatarSet(account: String, groupId: String, prepareId: String): ClientResult<MlsGroupAvatarSet> {
            avatarRevision += 1
            val av = MlsGroupAvatar("av-$avatarRevision", 100L + avatarRevision)
            group = group.copy(avatar = av, lastLogSeq = group.lastLogSeq + 1L)
            return ClientResult.Ready(MlsGroupAvatarSet(group.lastLogSeq, av))
        }

        override suspend fun avatarGet(account: String, groupId: String): ClientResult<MlsGroupAvatarFile> {
            avatarGetCalls += 1
            return ClientResult.Ready(MlsGroupAvatarFile(group.avatar, fixedAvatarFile?.absolutePath))
        }

        override suspend fun avatarClear(account: String, groupId: String): ClientResult<MlsGroupAvatarSet> {
            group = group.copy(avatar = null, lastLogSeq = group.lastLogSeq + 1L)
            return ClientResult.Ready(MlsGroupAvatarSet(group.lastLogSeq, null))
        }

        override fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()
    }

    @Test
    fun avatarInitialSetAndReplaceAtSameFilePathUpdatesGroupInfoAndListAndAllowsTappingAvatarToReplace() {
        val tempDir = Files.createTempDirectory("rf-mls-avatar-ui").toFile()
        val fixedFile = File(tempDir, "group_g1.png")
        try {
            val repo = FakeGroupRepo(fixedAvatarFile = fixedFile)
            val session = MlsGroupSession(repo, sessionScope)
            val infoVm = MlsInfoViewModel(session)
            val listVm = MlsGroupsViewModel(session)
            val emittedEvents = java.util.Collections.synchronizedList(mutableListOf<MlsInfoEvent>())
            val eventCollector = sessionScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                infoVm.events.collect { emittedEvents += it }
            }

            infoVm.onAction(MlsInfoAction.Open("acc-1", "g1"))
            listVm.onAction(MlsGroupsAction.Open("acc-1"))

            compose.setContent {
                val infoState by infoVm.state.collectAsState()
                val listState by listVm.state.collectAsState()
                RamfluxTheme {
                    androidx.compose.foundation.layout.Column {
                        MlsInfoScreen(state = infoState, onAction = infoVm::onAction)
                        MlsGroupsScreen(
                            state = listState,
                            onAction = listVm::onAction,
                            links = object : MlsLinkActions {
                                override fun copy(link: String) = Unit
                                override fun share(link: String) = Unit
                                override fun paste(): String? = null
                            },
                            rooted = true
                        )
                    }
                }
            }
            compose.waitForIdle()
            assertNull(infoVm.state.value.avatarPath)

            // 1. Set initial avatar (`av-1`).
            infoVm.onAction(MlsInfoAction.UploadAvatar(solidPngBytes(Color.RED)))
            compose.waitForIdle()
            runBlocking {
                withTimeout(5_000L) {
                    infoVm.state.first { it.avatarId == "av-1" && it.avatarPath == fixedFile.absolutePath }
                    listVm.state.first {
                        val firstRow = it.rows.firstOrNull()
                        firstRow?.avatarId == "av-1" && firstRow.avatarPath == fixedFile.absolutePath
                    }
                }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("mls-info-avatar").assertExists()
            compose.onNodeWithTag("mls-info-avatar-change").assertExists()
            compose.onNodeWithTag("mls-info-avatar-clear").assertExists()

            // 2. When avatar is ALREADY set, tapping either the avatar circle OR the Change button opens PickAvatar for direct replacement!
            emittedEvents.clear()
            compose.onNodeWithTag("mls-info-avatar").performClick()
            compose.waitUntil(3_000L) { emittedEvents.size == 1 }
            compose.onNodeWithTag("mls-info-avatar-change").performClick()
            compose.waitUntil(3_000L) { emittedEvents.size == 2 }
            assertEquals(listOf(MlsInfoEvent.PickAvatar, MlsInfoEvent.PickAvatar), emittedEvents.toList())

            // 3. Replace avatar with second distinct image (`av-1` -> `av-2`) overwriting the EXACT same file path & mtime!
            val getsBeforeReplace = repo.avatarGetCalls
            infoVm.onAction(MlsInfoAction.UploadAvatar(solidPngBytes(Color.BLUE)))
            compose.waitForIdle()
            runBlocking {
                withTimeout(5_000L) {
                    infoVm.state.first { it.avatarId == "av-2" && it.avatarPath == fixedFile.absolutePath }
                    listVm.state.first {
                        val firstRow = it.rows.firstOrNull()
                        firstRow?.avatarId == "av-2" && firstRow.avatarPath == fixedFile.absolutePath
                    }
                }
            }
            assertTrue("group.avatar.get must re-run on avatar_id change", repo.avatarGetCalls > getsBeforeReplace)
            assertEquals("av-2", infoVm.state.value.avatarId)
            assertEquals("av-2", listVm.state.value.rows.single().avatarId)
            eventCollector.cancel()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun createGroupScreenSubmitsMultilineDescriptionAndBlocksOversizedDescription() {
        val repo = FakeGroupRepo()
        val session = MlsGroupSession(repo, sessionScope)
        val vm = MlsCreateViewModel(session)
        vm.onAction(MlsCreateAction.Open("acc-1"))

        compose.setContent {
            val state by vm.state.collectAsState()
            RamfluxTheme {
                MlsCreateScreen(state = state, onAction = vm::onAction)
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("mls-create-description").assertExists()
        compose.onNode(hasAnyAncestor(hasTestTag("mls-create-name")) and hasSetTextAction())
            .performTextInput("Security Team")

        // Negative control: > 512 chars flags TOO_LONG, disables `mls-create-submit`, and blocks RPC submission.
        val oversized = "x".repeat(513)
        vm.onAction(MlsCreateAction.Description(oversized))
        compose.waitForIdle()
        assertEquals(MlsDescriptionError.TOO_LONG, vm.state.value.descriptionError)
        compose.onNodeWithTag("mls-create-submit").assertIsNotEnabled()
        vm.onAction(MlsCreateAction.Submit)
        compose.waitForIdle()
        assertTrue("oversized description must submit zero group.create calls", repo.createdCalls.isEmpty())

        // Positive control: multiline description <= 512 chars enables Create and submits preserved `\n`.
        val descInput = compose.onNode(hasAnyAncestor(hasTestTag("mls-create-description")) and hasSetTextAction())
        descInput.performTextClearance()
        descInput.performTextInput("Welcome to Security Team\n1. Verify commits")
        compose.waitForIdle()
        assertNull(vm.state.value.descriptionError)
        compose.onNodeWithTag("mls-create-submit").performScrollTo().assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(1, repo.createdCalls.size)
        assertEquals("Security Team", repo.createdCalls[0].first)
        assertEquals("Welcome to Security Team\n1. Verify commits", repo.createdCalls[0].third)
    }

    @Test
    fun groupInfoScreenRendersMultilineDescriptionSupportsAdminEditAndClearAndForbidsNonAdminEdit() {
        // Part A: Admin flow — empty -> Add description -> Save multiline -> Edit & Clear to "" + >512 negative control.
        val adminRepo = FakeGroupRepo(initialRole = MlsGroupRole.ADMIN, initialDescription = "")
        val adminSession = MlsGroupSession(adminRepo, sessionScope)
        val adminVm = MlsInfoViewModel(adminSession)
        adminVm.onAction(MlsInfoAction.Open("acc-1", "g1"))

        val isAdminView = kotlinx.coroutines.flow.MutableStateFlow(true)
        val memberRepo = FakeGroupRepo(
            initialRole = MlsGroupRole.MEMBER,
            initialDescription = "Read-only notice\nSecond line"
        )
        val memberSession = MlsGroupSession(memberRepo, sessionScope)
        val memberVm = MlsInfoViewModel(memberSession)
        memberVm.onAction(MlsInfoAction.Open("acc-2", "g1"))

        compose.setContent {
            val showAdmin by isAdminView.collectAsState()
            val adminState by adminVm.state.collectAsState()
            val memberState by memberVm.state.collectAsState()
            RamfluxTheme {
                if (showAdmin) {
                    MlsInfoScreen(state = adminState, onAction = adminVm::onAction)
                } else {
                    MlsInfoScreen(state = memberState, onAction = memberVm::onAction)
                }
            }
        }
        compose.waitForIdle()

        // Initially empty: `mls-info-description` is hidden, `mls-edit-description` ("Add group description") is shown.
        compose.onNodeWithTag("mls-info-description").assertDoesNotExist()
        compose.onNodeWithTag("mls-edit-description").assertExists().performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("mls-info-description-input").assertExists()
        compose.onNodeWithText("0 / 512").assertExists()

        // Negative control: > 512 chars shows live over-limit counter + error and disables Save (`mls-info-description-save`).
        adminVm.onAction(MlsInfoAction.DescriptionDraft("z".repeat(513)))
        compose.waitForIdle()
        compose.onNodeWithText("513 / 512", substring = true).assertExists()
        compose.onNodeWithText("Use at most 512 characters", substring = true).assertExists()
        compose.onNodeWithTag("mls-info-description-save").assertIsNotEnabled()

        // Positive: multiline description saves via `group.settings.set` and renders in `mls-info-description`.
        val editorInput = compose.onNode(hasAnyAncestor(hasTestTag("mls-info-description-input")) and hasSetTextAction())
        editorInput.performTextClearance()
        editorInput.performTextInput("Daily standup 10:00\nTbilisi UTC+4")
        compose.waitForIdle()
        compose.onNodeWithTag("mls-info-description-save").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(listOf("Daily standup 10:00\nTbilisi UTC+4"), adminRepo.descriptionSetCalls)
        compose.onNodeWithTag("mls-info-description").assertExists()
        compose.onNodeWithText("Daily standup 10:00\nTbilisi UTC+4").assertExists()

        // Admin clears description back to `""`.
        compose.onNodeWithTag("mls-edit-description").assertExists().performClick()
        compose.waitForIdle()
        compose.onNode(hasAnyAncestor(hasTestTag("mls-info-description-input")) and hasSetTextAction())
            .performTextClearance()
        compose.waitForIdle()
        compose.onNodeWithTag("mls-info-description-save").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(listOf("Daily standup 10:00\nTbilisi UTC+4", ""), adminRepo.descriptionSetCalls)
        compose.onNodeWithTag("mls-info-description").assertDoesNotExist()
        compose.onNodeWithTag("mls-edit-description").assertExists()

        // Part B: Negative control — non-admin member sees multiline `mls-info-description` with ZERO edit button!
        isAdminView.value = false
        compose.waitForIdle()
        compose.onNodeWithTag("mls-info-description").assertExists()
        compose.onNodeWithText("Read-only notice\nSecond line").assertExists()
        compose.onNodeWithTag("mls-edit-description").assertDoesNotExist()

        // Even programmatic EditDescription / SaveDescription actions on non-admin ViewModel are rejected with zero RPCs.
        memberVm.onAction(MlsInfoAction.EditDescription)
        memberVm.onAction(MlsInfoAction.DescriptionDraft("Tamper"))
        memberVm.onAction(MlsInfoAction.SaveDescription)
        compose.waitForIdle()
        assertEquals(false, memberVm.state.value.editingDescription)
        assertTrue("non-admin must emit zero setDescription calls", memberRepo.descriptionSetCalls.isEmpty())
    }
}
