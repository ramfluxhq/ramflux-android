// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.MediaStager
import org.ramflux.data.MediaThumbnail
import org.ramflux.data.StagedMedia
import org.ramflux.data.StickerGuard
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StickerChatFlowTest {
    @get:Rule val compose = createComposeRule()

    private val clock = Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneOffset.UTC)
    private val stamp = Instant.parse("2026-12-14T11:30:00Z").epochSecond

    @Test
    fun expressionTrayOpensFromComposerAndSingleTapEmitsSendSticker() {
        val actions = mutableListOf<ChatAction>()
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    ChatState(loaded = true, canSend = true),
                    { actions.add(it) },
                    clock = clock
                )
            }
        }
        compose.onNodeWithTag("composer-expression", useUnmergedTree = true).assertExists().performClick()
        compose.onNodeWithTag("expression-tray", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("sticker-pack-fluent3d", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("sticker-pack-blobs", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("sticker-fluent3d-rofl", useUnmergedTree = true).assertExists().performClick()
        compose.runOnIdle {
            assertEquals(ChatAction.SendSticker("fluent3d", "rofl"), actions.last())
        }
    }

    @Test
    fun chromelessStickerRendersAndMlsGroupAllowsLongPressReactions() {
        val actions = mutableListOf<ChatAction>()
        val sticker = AttachmentItem(
            messageId = "l1",
            index = 0,
            kind = AttachmentKind.IMAGE,
            fileName = "rf-sticker-fluent3d-rofl.webp",
            size = 7_242L,
            aspect = 1f,
            status = AttachmentStatus.READY,
            localPath = null,
            mime = "image/webp",
            width = 256,
            height = 256,
            animatedFlag = false
        )
        val row = MessageItem(
            id = "l1",
            sender = "Peer",
            own = false,
            deleted = false,
            content = UiText.Data(""),
            sentAt = stamp,
            attachments = persistentListOf(sticker)
        )
        val state = mutableStateOf(
            ChatState(
                conversationId = "g1",
                groupId = "g1",
                loaded = true,
                canSend = true,
                rows = persistentListOf(row),
                mls = MlsChatUi()
            )
        )
        compose.setContent {
            RamfluxTheme {
                ChatScreen(state.value, { actions.add(it) }, clock = clock)
            }
        }
        compose.onNodeWithTag("sticker-l1", useUnmergedTree = true).assertExists().performTouchInput { longClick() }
        compose.runOnIdle { assertEquals(ChatAction.Select("l1"), actions.last()) }
        compose.runOnIdle { state.value = state.value.copy(selectedId = "l1") }
        compose.onNodeWithTag("message-reactions", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("message-menu", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Copy text").assertDoesNotExist()
    }

    @Test
    fun directChatViewModelSendsStickerWithoutPreviewAndPreservesWebpMetadata() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val tempDir = Files.createTempDirectory("vm-sticker-test").toFile()
        try {
            val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
            val accounts = FakeChatAccounts()
            val session = FakeChatSession()
            val drafts = FakeChatDrafts()
            val media = FakeChatMedia()
            val stickerFile = File(tempDir, "stage-sticker.webp").apply {
                writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x00, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50))
            }
            val thumbBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x00, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50)
            val stager = object : MediaStager {
                override suspend fun image(account: String, uri: String): StagedMedia? = null
                override suspend fun file(account: String, uri: String): StagedMedia? = null
                override suspend fun sticker(account: String, packId: String, stickerId: String): StagedMedia = StagedMedia(
                    file = stickerFile,
                    fileName = StickerGuard.fileName(packId, stickerId),
                    mime = "image/webp",
                    width = 256,
                    height = 256,
                    animated = false,
                    thumbnail = MediaThumbnail("image/webp", 192, 192, thumbBytes)
                )
                override fun dropMemory() = Unit
            }
            val vm = ChatViewModel(history, accounts, session, drafts, media, stager)
            val collector = launch { vm.state.collect() }
            vm.onAction(ChatAction.Load("a", "c"))
            advanceUntilIdle()
            vm.onAction(ChatAction.SendSticker("fluent3d", "rofl"))
            advanceUntilIdle()

            assertNull("Sticker send must bypass send preview sheet", vm.state.value.preview)
            assertEquals(1, media.sent.size)
            assertEquals(listOf(""), media.captions)
            val item = media.sent.single().single()
            assertEquals("rf-sticker-fluent3d-rofl.webp", item.fileName)
            assertEquals("image/webp", item.mime)
            assertEquals(256, item.width)
            assertEquals(256, item.height)
            assertEquals(false, item.animated)
            assertNotNull(item.thumbnail)
            assertEquals("image/webp", item.thumbnail?.mime)
            assertEquals(192, item.thumbnail?.width)
            assertEquals(192, item.thumbnail?.height)
            assertTrue(item.thumbnail!!.bytes.size <= StickerGuard.THUMB_MAX_BYTES)
            collector.cancel()
        } finally {
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }
}
