// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupMember
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupWarning
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.media.LocalVideoSource
import org.ramflux.media.VideoContainerSniffer
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-mdpi")
class MentionAndVideoTest {
    @get:Rule val compose = createComposeRule()

    private val stamp = 1_700_000_000L
    private val clock = Clock.fixed(Instant.ofEpochSecond(stamp + 600), ZoneOffset.UTC)

    private fun sampleMembers(): List<MlsGroupMember> = listOf(
        MlsGroupMember("a-me", "Self User", MlsGroupRole.OWNER, aiFlag = false, devices = 1L, isMe = true),
        MlsGroupMember("a-alice", "Alice", MlsGroupRole.MEMBER, aiFlag = false, devices = 1L, isMe = false),
        MlsGroupMember("a-prx", "PRX Bot", MlsGroupRole.MEMBER, aiFlag = true, devices = 1L, isMe = false),
        MlsGroupMember("a-bob", "Bob", MlsGroupRole.ADMIN, aiFlag = false, devices = 2L, isMe = false)
    )

    private fun sampleGroup(id: String = "g1") = MlsGroup(
        groupId = id,
        name = "QA Group",
        members = 4L,
        agents = 1L,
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
        lastActivityAt = stamp * 1_000L,
        unread = 0L,
        unreadMentions = 0L,
        readLogSeq = 1L,
        lastPost = null
    )

    private fun minimalMp4Bytes(): ByteArray = byteArrayOf(
        0x00, 0x00, 0x00, 0x14, 0x66, 0x74, 0x79, 0x70,
        0x69, 0x73, 0x6F, 0x6D, 0x00, 0x00, 0x02, 0x00,
        0x69, 0x73, 0x6F, 0x6D,
        0x00, 0x00, 0x00, 0x08, 0x6D, 0x6F, 0x6F, 0x76
    )

    @Test
    fun inlineMentionOverlayRendersAboveComposerKeepsFocusAndHasNoRedundantControls() {
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(sampleGroup(groupId))
            override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 1L, false))

            override suspend fun members(account: String, groupId: String, cursor: String?) =
                ClientResult.Ready(MlsGroupPage(sampleMembers(), null))
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val session = MlsGroupSession(repo, scope)
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
            vm.onAction(ChatAction.Load("a", "g1", "g1", "QA Group"))

            compose.setContent {
                val state by vm.state.collectAsState()
                RamfluxTheme {
                    Box(Modifier.size(393.dp, 852.dp)) {
                        ChatScreen(state, vm::onAction, clock = clock, bottomInset = WindowInsets(bottom = 34.dp))
                    }
                }
            }
            compose.waitForIdle()

            // Negative controls: redundant @ button, modal sheet, and menu mention action are completely absent.
            compose.onNodeWithTag("mls-mention", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("mls-mention-picker", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithContentDescription("More", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Mention a member", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("chat-menu-scrim", useUnmergedTree = true).performClick()
            compose.waitForIdle()

            // Focus composer and type email -> negative control: overlay stays absent.
            val input = compose.onNode(hasSetTextAction())
            input.performClick()
            input.performTextInput("user@example.com")
            compose.waitForIdle()
            compose.onNodeWithTag("mls-mention-overlay", useUnmergedTree = true).assertDoesNotExist()

            // Clear and type "@" -> inline overlay opens above composer with AI marker while composer keeps focus.
            vm.onAction(ChatAction.Draft(""))
            compose.waitForIdle()
            input.performClick()
            input.performTextInput("@")
            compose.waitForIdle()

            val overlay = compose.onNodeWithTag("mls-mention-overlay", useUnmergedTree = true)
            overlay.assertIsDisplayed()
            compose.onAllNodesWithTag("mls-mention-row", useUnmergedTree = true).assertCountEquals(3)
            compose.onNodeWithTag("ai-marker", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag("mls-mention-picker", useUnmergedTree = true).assertDoesNotExist()
            val overlayBounds = overlay.fetchSemanticsNode().boundsInRoot
            val composerBounds = compose.onNodeWithTag("composer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue(
                "overlay (${overlayBounds.bottom}) must float above composer (${composerBounds.top})",
                overlayBounds.bottom <= composerBounds.top + 1f
            )
            // Focus stays on the text field (never stolen by overlay!).
            input.assertIsFocused()

            // Type "prx" to filter live, tap PRX Bot -> replaces "@prx" with "@PRX Bot " and closes overlay.
            input.performTextInput("prx")
            compose.waitForIdle()
            compose.onAllNodesWithTag("mls-mention-row", useUnmergedTree = true).assertCountEquals(1)
            compose.onNodeWithText("PRX Bot", useUnmergedTree = true).performClick()
            compose.waitForIdle()

            assertEquals("@PRX Bot ", vm.state.value.draft)
            compose.onNodeWithTag("mls-mention-overlay", useUnmergedTree = true).assertDoesNotExist()
            input.assertIsFocused()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun extensionlessMp4ExtractsWithRealMedia3SnifferCorruptBytesFailClosedAndHandoverResolvesMime() {
        val dir = Files.createTempDirectory("media3-sniff").toFile()
        try {
            val extensionlessMp4 = File(dir, "9f86d081884c7d65-0").apply { writeBytes(minimalMp4Bytes()) }
            val binMp4 = File(dir, "forward1234.bin").apply { writeBytes(minimalMp4Bytes()) }
            val corrupt = File(dir, "corrupt-0").apply { writeBytes("definitely not a video stream".toByteArray()) }
            val empty = File(dir, "empty-0").apply { writeBytes(ByteArray(0)) }
            val missing = File(dir, "missing-0")

            // Positive controls: extensionless and .bin valid MP4 pass container sniffing, LocalVideoSource, and real Media3 extractors.
            assertEquals("video/mp4", VideoContainerSniffer.sniffFile(extensionlessMp4))
            val prepared = LocalVideoSource.prepare(extensionlessMp4, "application/octet-stream")
            assertNotNull(prepared)
            assertEquals("video/mp4", prepared?.mimeType)
            assertEquals(Uri.fromFile(extensionlessMp4), prepared?.uri)
            assertTrue("real Media3 Mp4Extractor must sniff extensionless MP4", LocalVideoSource.canExtract(extensionlessMp4))
            assertTrue("real Media3 Mp4Extractor must sniff .bin MP4", LocalVideoSource.canExtract(binMp4))

            // Negative controls: corrupt bytes, 0-byte, and missing files fail closed cleanly.
            assertNull(VideoContainerSniffer.sniffFile(corrupt))
            assertFalse("corrupt non-video bytes must be rejected by Media3 extractors", LocalVideoSource.canExtract(corrupt))
            assertNull(LocalVideoSource.prepare(empty))
            assertFalse(LocalVideoSource.canExtract(empty))
            assertNull(LocalVideoSource.prepare(missing))
            assertFalse(LocalVideoSource.canExtract(missing))

            // ChatFileHandover resolves MIME from container bytes, appends matching extension, and grants read URI permission.
            val resolved = ChatFileHandover.resolveMime(extensionlessMp4.path, "application/octet-stream", "clip")
            assertEquals("video/mp4", resolved)
            assertEquals("clip.mp4", ChatFileHandover.handoverFileName("clip", resolved))
            assertEquals("movie.mov", ChatFileHandover.handoverFileName("movie.mov", "video/quicktime"))
            val intent = ChatFileHandover.buildOpenIntent(Uri.parse("content://org.ramflux.chatmedia/handover/clip.mp4"), resolved)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("video/mp4", intent.type)
            assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
            assertNotNull(intent.clipData)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun viewerSwipeDownDismissesAndMissingVideoPathFailsClosedWithFallbackButton() {
        val dir = Files.createTempDirectory("viewer-ui").toFile()
        try {
            val emptyVideo = File(dir, "empty-video").apply { writeBytes(ByteArray(0)) }
            val actions = mutableListOf<ChatAction>()
            val state by mutableStateOf(
                ChatState(
                    loaded = true,
                    canSend = true,
                    viewer = AttachmentItem(
                        messageId = "m1",
                        index = 0,
                        kind = AttachmentKind.VIDEO,
                        fileName = "broken.mp4",
                        size = 0L,
                        aspect = 16f / 9f,
                        status = AttachmentStatus.READY,
                        localPath = emptyVideo.path,
                        mime = "video/mp4"
                    )
                )
            )
            compose.setContent {
                RamfluxTheme {
                    Box(Modifier.size(393.dp, 852.dp).testTag("frame")) {
                        ChatScreen(state, { actions += it }, clock = clock, bottomInset = WindowInsets(bottom = 34.dp))
                    }
                }
            }
            compose.waitForIdle()

            // Empty/corrupt video path fails closed immediately with error bar and OpenElsewhere fallback (never infinite spinner).
            compose.onNodeWithTag("viewer-error", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag("viewer-open-elsewhere", useUnmergedTree = true).assertIsDisplayed().performClick()
            assertEquals(listOf<ChatAction>(ChatAction.OpenElsewhere("m1/0")), actions)

            // Negative control: short downward drag below threshold does NOT dismiss.
            actions.clear()
            compose.onNodeWithTag("media-viewer", useUnmergedTree = true).performTouchInput {
                down(Offset(centerX, 200f))
                moveBy(Offset(0f, 30f))
                up()
            }
            compose.waitForIdle()
            assertTrue("tiny drag below threshold must not dismiss", actions.none { it is ChatAction.CloseViewer })

            // Positive control: Telegram-style swipe-down dismisses the fullscreen Viewer cleanly.
            compose.onNodeWithTag("media-viewer", useUnmergedTree = true).performTouchInput {
                swipeDown(startY = 180f, endY = 620f)
            }
            compose.waitForIdle()
            assertTrue("swipe-down must emit CloseViewer", actions.any { it is ChatAction.CloseViewer })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun membershipUnconfirmedBannerIsDismissibleWhileUnknownBannerStaysNonHideable() {
        val actions = mutableListOf<ChatAction>()
        val state = ChatState(
            conversationId = "g1",
            groupId = "g1",
            loaded = true,
            canSend = true,
            mls = MlsChatUi(
                banners = kotlinx.collections.immutable.persistentListOf(
                    MlsBannerUi(MlsGroupWarning.MembershipUnconfirmed, hideable = true),
                    MlsBannerUi(MlsGroupWarning.Unknown("unrecognized_future"), hideable = false)
                )
            )
        )
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.size(393.dp, 852.dp)) {
                    ChatScreen(state, { actions += it }, clock = clock, bottomInset = WindowInsets(bottom = 34.dp))
                }
            }
        }
        compose.waitForIdle()

        // Positive control: membership_unconfirmed renders localized copy and an explicit Hide button.
        compose.onNodeWithTag("mls-warning-membership_unconfirmed", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("confirm your group membership", substring = true, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("mls-warning-hide-membership_unconfirmed", useUnmergedTree = true)
            .assertIsDisplayed()
            .performClick()
        compose.waitForIdle()
        assertTrue(ChatAction.MlsHideBanner("membership_unconfirmed") in actions)

        // Negative control: unknown warning has no Hide button.
        compose.onNodeWithTag("mls-warning-unrecognized_future", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("mls-warning-hide-unrecognized_future", useUnmergedTree = true).assertDoesNotExist()
    }
}
