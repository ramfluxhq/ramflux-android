// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.uiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatScreenTest {
    @get:Rule val compose = createComposeRule()

    private val stamp = 1_700_000_000L
    private val clock = Clock.fixed(Instant.ofEpochSecond(stamp + 600), ZoneOffset.UTC)

    @Test fun draftIsAnActionAndBlockedSendCannotFire() {
        val actions = mutableListOf<ChatAction>()
        compose.setContent {
            RamfluxTheme {
                ChatScreen(ChatState(loaded = true, draft = "Draft", unavailable = UiText.Data("Sending unavailable")), { actions.add(it) })
            }
        }
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithText("Draft").performTextInput("!")
        compose.runOnIdle { assertTrue(actions.single() is ChatAction.Draft) }
    }

    @Test fun deletedRowAndReadErrorRenderWithoutEmptyHistoryClaim() {
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    ChatState(
                        problem = UiText.Data("Read failed"),
                        rows = persistentListOf(MessageItem("m", "", false, true, UiText.Data("Message deleted")))
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithText("Read failed").assertExists()
        compose.onNodeWithText("No messages").assertDoesNotExist()
        compose.onNodeWithText("Message deleted").assertExists()
    }

    @Test fun headerShowsTheTitleNeverTheConversationIdAndHasNoRefreshButton() {
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    ChatState(
                        conversationId = "conversation-id",
                        title = UiText.Data("Project"),
                        loaded = true,
                        rows = persistentListOf(MessageItem("one", "Peer", false, false, UiText.Data("Hello"), stamp))
                    ),
                    {},
                    clock = clock
                )
            }
        }
        compose.onNodeWithText("Project").assertExists()
        compose.onNodeWithText("conversation-id", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Refresh").assertDoesNotExist()
        compose.onNodeWithContentDescription("Navigate up").assertExists()
    }

    @Test fun ownGroupMessagesSitOnTheEndSideAndOnlyIncomingOnesShowTheSender() {
        compose.setContent {
            RamfluxTheme {
                Box(Modifier.width(300.dp).testTag("frame")) {
                    ChatScreen(
                        ChatState(
                            conversationId = "conversation-id",
                            groupId = "group-id",
                            title = UiText.Data("Team"),
                            loaded = true,
                            rows = persistentListOf(
                                MessageItem("in", "Peer name", false, false, UiText.Data("Incoming text"), stamp),
                                MessageItem("mine", "Self name", true, false, UiText.Data("Own text"), stamp)
                            )
                        ),
                        {},
                        clock = clock
                    )
                }
            }
        }
        val incoming = compose.onNodeWithTag("in", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val own = compose.onNodeWithTag("mine", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val frame = compose.onNodeWithTag("frame").fetchSemanticsNode().boundsInRoot
        val gutter = frame.width / 10f
        assertTrue("incoming starts at the start side: $incoming in $frame", incoming.left - frame.left < gutter)
        assertTrue("own ends at the end side: $own in $frame", frame.right - own.right < gutter)
        assertTrue("own is not on the start side: $own", own.left - frame.left > gutter)
        compose.onNodeWithText("Peer name", substring = true).assertExists()
        compose.onNodeWithText("Self name", substring = true).assertDoesNotExist()
    }

    @Test fun aDetailPaneHidesTheBackControl() {
        compose.setContent { RamfluxTheme { ChatScreen(ChatState(loaded = true), {}, rooted = true) } }
        compose.onNodeWithContentDescription("Navigate up").assertDoesNotExist()
    }

    @Test fun stampsAreTimeOnlyWithADateChipAndTheUnreadDivider() {
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    ChatState(
                        loaded = true,
                        firstUnreadId = "two",
                        rows = persistentListOf(
                            MessageItem("one", "Peer", false, false, UiText.Data("First"), stamp),
                            MessageItem("two", "Peer", false, false, UiText.Data("Second"), stamp + 60)
                        )
                    ),
                    {},
                    clock = clock
                )
            }
        }
        val time = DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(Locale.US, "hm"), Locale.US)
            .format(Instant.ofEpochSecond(stamp).atZone(ZoneOffset.UTC))
        val dateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(Locale.US)
            .format(Instant.ofEpochSecond(stamp).atZone(ZoneOffset.UTC))
        compose.onNodeWithText(time).assertExists()
        compose.onNodeWithText(dateTime).assertDoesNotExist()
        compose.onNodeWithText("Today").assertExists()
        compose.onNodeWithText("Unread messages").assertExists()
    }

    @Test fun longPressOpensKitActionsAndTheyEmitActions() {
        val actions = mutableListOf<ChatAction>()
        val row = MessageItem("one", "Peer", false, false, UiText.Data("Hello"), stamp)
        val state = androidx.compose.runtime.mutableStateOf(ChatState(loaded = true, rows = persistentListOf(row)))
        compose.setContent { RamfluxTheme { ChatScreen(state.value, { actions.add(it) }, clock = clock) } }
        compose.onNodeWithTag("one", useUnmergedTree = true).performTouchInput { longClick() }
        compose.runOnIdle { assertEquals(ChatAction.Select("one"), actions.last()) }
        compose.runOnIdle { state.value = state.value.copy(selectedId = "one") }
        compose.onNodeWithTag("message-menu").assertExists()
        compose.onNodeWithText("Edit").assertDoesNotExist()
        // Anytime bidirectional 1:1 delete: either participant can delete peer-authored messages for everyone, while Edit stays own-only.
        compose.onNodeWithText("Delete for everyone").assertExists()
        compose.onNodeWithText("Delete for me").assertExists()
        compose.onNodeWithContentDescription("Reply").performClick()
        compose.runOnIdle { assertEquals(ChatAction.Reply, actions.last()) }
        compose.onNodeWithContentDescription("Copy text").performClick()
        compose.runOnIdle { assertEquals(ChatAction.Copy, actions.last()) }
        compose.onNodeWithContentDescription("React with \uD83D\uDC4D").performClick()
        compose.runOnIdle { assertEquals(ChatAction.React("\uD83D\uDC4D"), actions.last()) }
        compose.onNodeWithTag("message-actions-scrim").performTouchInput { click(topCenter) }
        compose.runOnIdle { assertEquals(ChatAction.Dismiss, actions.last()) }
    }

    @Test fun ownMessagesOfferEditAndDeletedOnesOfferNothing() {
        val actions = mutableListOf<ChatAction>()
        val rows = persistentListOf(
            MessageItem("own", "Self", true, false, UiText.Data("Mine"), stamp),
            MessageItem("gone", "", false, true, UiText.Data("Message deleted"), stamp)
        )
        val state = androidx.compose.runtime.mutableStateOf(ChatState(loaded = true, rows = rows, selectedId = "own"))
        compose.setContent { RamfluxTheme { ChatScreen(state.value, { actions.add(it) }, clock = clock) } }
        compose.onNodeWithText("Delete for everyone").assertExists()
        compose.onNodeWithContentDescription("Edit").performClick()
        compose.runOnIdle { assertEquals(ChatAction.Edit, actions.last()) }
        compose.runOnIdle { state.value = state.value.copy(selectedId = "gone") }
        compose.onNodeWithTag("message-menu").assertDoesNotExist()
    }

    @Test fun failedLocalMessagesOfferRetryAndQueuedOnesShowTheOfflineNotice() {
        val actions = mutableListOf<ChatAction>()
        val rows = persistentListOf(
            MessageItem("local:1", "", true, false, UiText.Data("Unsent"), stamp, delivery = LocalDelivery.FAILED),
            MessageItem("local:2", "", true, false, UiText.Data("Waiting"), stamp, delivery = LocalDelivery.QUEUED)
        )
        compose.setContent {
            RamfluxTheme { ChatScreen(ChatState(loaded = true, rows = rows, queued = true), { actions.add(it) }, clock = clock) }
        }
        compose.onNodeWithText("Failed · Tap to retry").assertExists()
        compose.onNodeWithText("Queued").assertExists()
        compose.onNodeWithTag("chat-offline", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("chat-retry-icon", useUnmergedTree = true).performClick()
        compose.runOnIdle { assertEquals(ChatAction.Retry("local:1"), actions.last()) }
        compose.onNodeWithTag("chat-retry", useUnmergedTree = true).performClick()
        compose.runOnIdle { assertEquals(2, actions.count { it == ChatAction.Retry("local:1") }) }
    }

    @Test fun headerActionsAppearOnlyWhenTheHostWiresThem() {
        val actions = mutableListOf<ChatAction>()
        val state = ChatState(loaded = true, rows = persistentListOf(MessageItem("m", "Peer", false, false, UiText.Data("Hi"), stamp)))
        compose.setContent {
            RamfluxTheme { ChatScreen(state, { actions.add(it) }, clock = clock, showDetails = true, showCall = true) }
        }
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Media and files").assertExists()
        compose.onNodeWithText("Conversation details").performClick()
        compose.runOnIdle { assertEquals(ChatAction.Details, actions.last()) }
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Media and files").performClick()
        compose.runOnIdle { assertEquals(ChatAction.OpenGallery, actions.last()) }
        compose.onNodeWithContentDescription("Call").performClick()
        compose.runOnIdle { assertEquals(ChatAction.Call, actions.last()) }
        compose.runOnIdle { assertTrue(actions.any { it is ChatAction.Shown && it.id == "m" }) }
    }

    @Test fun newestCallSummaryRowEmitsShownForReadMarking() {
        val actions = mutableListOf<ChatAction>()
        val state = ChatState(
            loaded = true,
            rows = persistentListOf(
                MessageItem("m", "Peer", false, false, UiText.Data("Hi"), stamp),
                CallItem("call-1", stamp + 60, own = false)
            )
        )
        compose.setContent {
            RamfluxTheme { ChatScreen(state, { actions.add(it) }, clock = clock) }
        }
        compose.runOnIdle { assertTrue(actions.any { it is ChatAction.Shown && it.id == "call-1" }) }
    }

    @Test fun agentDirectChatHidesVoiceAndVideoCallActions() {
        val state = ChatState(
            loaded = true,
            title = UiText.Data("Sylvode Approval"),
            titleAi = true,
            agentVoiceCallCapable = false,
            rows = persistentListOf(MessageItem("m", "Sylvode Approval", false, false, UiText.Data("Ready"), stamp))
        )
        compose.setContent {
            RamfluxTheme { ChatScreen(state, {}, clock = clock, showDetails = true, showCall = true, showVideoCall = true) }
        }
        compose.onNodeWithContentDescription("Call").assertDoesNotExist()
        compose.onNodeWithContentDescription("Video call").assertDoesNotExist()
    }

    @Test fun voiceCapableAgentDirectChatShowsAudioCallOnlyAndHidesVideoCall() {
        val actions = mutableListOf<ChatAction>()
        val state = ChatState(
            loaded = true,
            title = UiText.Data("QA-Bot-R4"),
            titleAi = true,
            agentVoiceCallCapable = true,
            rows = persistentListOf(MessageItem("m", "QA-Bot-R4", false, false, UiText.Data("Ready"), stamp))
        )
        compose.setContent {
            RamfluxTheme {
                ChatScreen(state, { actions += it }, clock = clock, showDetails = true, showCall = true, showVideoCall = true)
            }
        }
        compose.onNodeWithContentDescription("Video call").assertDoesNotExist()
        compose.onNodeWithContentDescription("Call").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ChatAction.Call), actions.filter { it == ChatAction.Call || it == ChatAction.VideoCall })
        }
    }

    @Test fun preHydrationLoadingHeaderSuppressesCallActionsUntilTitleAiResolves() {
        val state = ChatState(
            loaded = false,
            loading = true,
            title = UiText.Data("QA-Bot-R4"),
            titleAi = false
        )
        compose.setContent {
            RamfluxTheme { ChatScreen(state, {}, clock = clock, showDetails = true, showCall = true, showVideoCall = true) }
        }
        compose.onNodeWithContentDescription("Call").assertDoesNotExist()
        compose.onNodeWithContentDescription("Video call").assertDoesNotExist()
    }

    @Test fun theReactionPlusOpensThePlatformEmojiPicker() {
        val state = ChatState(
            loaded = true,
            canSend = true,
            selectedId = "m",
            rows = persistentListOf(MessageItem("m", "Peer", false, false, UiText.Data("Hi"), stamp))
        )
        compose.setContent { RamfluxTheme { ChatScreen(state, {}, clock = clock) } }
        compose.onNodeWithContentDescription("More reactions").performClick()
        compose.onNodeWithTag("emoji-picker").assertExists()
    }

    @Test fun anArabicMessageInAnEnglishInterfaceIsRightToLeft() {
        val arabic = "\u0645\u0631\u062D\u0628\u0627 \u0628\u0643"
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("en"))) {
                RamfluxTheme {
                    ChatScreen(ChatState(loaded = true, rows = persistentListOf(message("a", arabic))), {}, clock = clock)
                }
            }
        }
        assertEquals(ResolvedTextDirection.Rtl, paragraph(arabic))
    }

    @Test fun anEnglishMessageInARightToLeftInterfaceIsLeftToRight() {
        val english = "Hello there"
        compose.setContent {
            RamfluxTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    ChatScreen(ChatState(loaded = true, rows = persistentListOf(message("e", english))), {}, clock = clock)
                }
            }
        }
        assertEquals(ResolvedTextDirection.Ltr, paragraph(english))
    }

    @Test fun theUndoSheetTitlesTheChangeAndEndsWithCancel() {
        val actions = mutableListOf<ChatAction>()
        val row = MessageItem(
            "s9",
            "",
            false,
            false,
            UiText.Data(""),
            stamp,
            service = true,
            line = GroupLine.Removed(GroupName("Ana", false), GroupName("Ben", false))
        )
        val state = ChatState(loaded = true, rows = persistentListOf(row), selectedId = "s9", mls = MlsChatUi(voidableRowId = "s9"))
        compose.setContent { RamfluxTheme { ChatScreen(state, { actions.add(it) }, clock = clock) } }
        compose.onNodeWithTag("mls-void-action-title", useUnmergedTree = true).assertTextContains("Ben", substring = true)
        compose.onNodeWithTag("mls-void-action").performClick()
        compose.onNodeWithTag("mls-void-action-cancel").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ChatAction.MlsUndo("s9"), ChatAction.Dismiss), actions.filter { it !is ChatAction.Shown })
        }
    }

    private fun message(id: String, text: String) = MessageItem(id, "Peer", false, false, UiText.Data(text), stamp)

    private fun paragraph(text: String): ResolvedTextDirection {
        val results = mutableListOf<TextLayoutResult>()
        val action = compose.onNodeWithText(text).fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)
        checkNotNull(action).action?.invoke(results)
        return results.single().getParagraphDirection(0)
    }

    private fun local(id: String, row: LocalRow, failure: UiText? = null, detail: UiText? = null, canRetry: Boolean = true) = MessageItem(
        id, "", true, false, UiText.Data(""), stamp,
        delivery = LocalDelivery.FAILED,
        attachments = persistentListOf(AttachmentItem(id, 0, AttachmentKind.FILE, "a.zip", 10, 1f, AttachmentStatus.DELETE_FAILED)),
        failure = failure, failureDetail = detail, local = row, canRetry = canRetry
    )

    private val button = SemanticsMatcher.expectValue(
        androidx.compose.ui.semantics.SemanticsProperties.Role,
        androidx.compose.ui.semantics.Role.Button
    )

    @Config(qualifiers = "w411dp-h2400dp")
    @Test
    fun theActionsUnderAFailedRowAreButtonsWithFullTargets() {
        val actions = mutableListOf<ChatAction>()
        val rows = persistentListOf(
            local("local:st", LocalRow.STOPPED, UiText.Data("Sending stopped."), UiText.Data("It may have reached the chat.")),
            local("local:un", LocalRow.UNDECIDED, UiText.Data("Not deleted for everyone."), UiText.Data("It may have reached the chat.")),
            local("local:ca", LocalRow.CANCELLED),
            local("local:cf", LocalRow.CANCELLED, canRetry = false)
        )
        compose.setContent { RamfluxTheme { ChatScreen(ChatState(loaded = true, rows = rows), { actions.add(it) }, clock = clock) } }
        for (tag in listOf("chat-delete-everyone", "chat-remove", "chat-retry", "chat-delete")) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().forEachIndexed { index, _ ->
                compose.onAllNodesWithTag(
                    tag,
                    useUnmergedTree = true
                )[index].assert(button).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            }
        }
        // Stopped: Delete for everyone and Remove; undecided: Retry and Remove; cancelled: Send again and Delete, and
        // only Delete when its files are gone.
        compose.onAllNodesWithTag("chat-delete-everyone", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithTag("chat-remove", useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodesWithTag("chat-retry", useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodesWithTag("chat-delete", useUnmergedTree = true).assertCountEquals(2)
        compose.onNodeWithText("Send again").assertExists()
        compose.onAllNodesWithTag("chat-delete-everyone", useUnmergedTree = true)[0].performClick()
        compose.runOnIdle { assertEquals(ChatAction.DeleteSend("local:st"), actions.last()) }
    }

    @Test fun aStoppedRowIsReadOnceAsOneElementThenItsButtons() {
        val rows =
            persistentListOf(
                local("local:st", LocalRow.STOPPED, UiText.Data("Sending stopped."), UiText.Data("It may have reached the chat."))
            )
        compose.setContent { RamfluxTheme { ChatScreen(ChatState(loaded = true, rows = rows), {}, clock = clock) } }
        // The two lines are one element; the alert mark beside the bubble does not repeat the first sentence.
        compose.onNode(hasText("Sending stopped.") and hasText("It may have reached the chat.")).assertExists()
        compose.onAllNodesWithContentDescription("Sending stopped.", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("Delete for everyone", useUnmergedTree = true).assertExists()
    }

    @Test fun theCancelOfAnIssuedSendIsNamedAsTheDeleteItStarts() {
        val issued =
            AttachmentItem("local:s", 0, AttachmentKind.IMAGE, "IMG_1.jpg", 10, 1f, AttachmentStatus.SENDING, progress = .6f, issued = true)
        val pending = AttachmentItem("local:p", 0, AttachmentKind.IMAGE, "IMG_2.jpg", 10, 1f, AttachmentStatus.PREPARING, progress = .2f)
        val rows = persistentListOf(
            MessageItem(
                "local:s",
                "",
                true,
                false,
                UiText.Data(""),
                stamp,
                delivery = LocalDelivery.SENDING,
                attachments = persistentListOf(issued)
            ),
            MessageItem(
                "local:p",
                "",
                true,
                false,
                UiText.Data(""),
                stamp,
                delivery = LocalDelivery.SENDING,
                attachments = persistentListOf(pending)
            )
        )
        compose.setContent { RamfluxTheme { ChatScreen(ChatState(loaded = true, rows = rows), {}, clock = clock) } }
        compose.onNodeWithContentDescription("Delete for everyone: image", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Cancel sending image", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithContentDescription("Cancel sending Image", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun aTransferRingReportsItsProgressAndState() {
        val item = AttachmentItem("m1", 0, AttachmentKind.IMAGE, "", 10, 1f, AttachmentStatus.LOADING, progress = .4f)
        val rows = persistentListOf(MessageItem("m1", "Ana", false, false, UiText.Data(""), stamp, attachments = persistentListOf(item)))
        compose.setContent { RamfluxTheme { ChatScreen(ChatState(loaded = true, rows = rows), {}, clock = clock) } }
        val ring = compose.onNodeWithTag("transfer-m1/0", useUnmergedTree = true)
        ring.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Downloading 40%"))
        ring.assert(
            SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo,
                androidx.compose.ui.semantics.ProgressBarRangeInfo(.4f, 0f..1f)
            )
        )
        ring.assert(
            SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription, listOf("Pause image"))
        )
    }

    @Test fun theRemoveAndDeleteConfirmationsStartOnTheirDismissButton() {
        val row =
            local("local:un", LocalRow.UNDECIDED, UiText.Data("Not deleted for everyone."), UiText.Data("It may have reached the chat."))
        var state by androidx.compose.runtime.mutableStateOf(
            ChatState(loaded = true, rows = persistentListOf(row), removeSend = "local:un")
        )
        compose.setContent { RamfluxTheme { ChatScreen(state, {}, clock = clock) } }
        compose.waitForIdle()
        compose.onNodeWithText("Remove from this phone?").assertExists()
        compose.onNodeWithText("Anyone who already received it keeps it.").assertExists()
        compose.onNodeWithTag("remove-send-dismiss", useUnmergedTree = true).assertIsFocused().assert(button)
        compose.onNodeWithTag("remove-send-confirm", useUnmergedTree = true).assertIsNotFocused()
        state = state.copy(removeSend = null, cancelSend = "local:un")
        compose.waitForIdle()
        compose.onNodeWithText("Keep sending").assertExists()
        compose.onNodeWithTag("cancel-send-dismiss", useUnmergedTree = true).assertIsFocused()

        state = state.copy(cancelSend = null, confirmDelete = DeleteConfirm("m", org.ramflux.data.MessageDeleteScope.EVERYONE))
        compose.waitForIdle()
        compose.onNodeWithText("Delete message for everyone?").assertExists()
        compose.onNodeWithText("This permanently removes the message and any attachments for both sides.").assertExists()
        compose.onNodeWithTag("delete-message-confirm", useUnmergedTree = true).assertExists()
        state = state.copy(confirmDelete = DeleteConfirm("m", org.ramflux.data.MessageDeleteScope.LOCAL))
        compose.waitForIdle()
        compose.onNodeWithText("Delete from your own devices?").assertExists()
        compose.onNodeWithText("This does not erase copies on other people's devices.").assertExists()
    }

    @Test fun floatingScrollToBottomAppearsWhenScrolledUpAndReturnsToNewest() {
        val rows = (1..30).map { index ->
            MessageItem(
                id = "m-$index",
                sender = if (index % 2 == 0) "You" else "Ana",
                own = index % 2 == 0,
                deleted = false,
                content = UiText.Data("Message number $index with enough text to fill a row."),
                sentAt = stamp + index * 60L
            )
        }.toPersistentList()
        compose.setContent {
            RamfluxTheme {
                ChatScreen(ChatState(loaded = true, rows = rows), {}, clock = clock)
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("chat-scroll-to-bottom").assertDoesNotExist()
        compose.onNodeWithTag("chat-timeline").performScrollToIndex(15)
        compose.waitForIdle()
        compose.onNodeWithTag("chat-scroll-to-bottom").assertExists()
        compose.onNodeWithContentDescription("Scroll to bottom").assertExists()
        compose.onNodeWithTag("chat-scroll-to-bottom").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("chat-scroll-to-bottom").assertDoesNotExist()
    }

    @Test fun availableFileAttachmentShowsSizeOnceWhileImageStillShowsDownloadSize() {
        val fileItem = AttachmentItem("m-file", 0, AttachmentKind.FILE, "report.pdf", 20_000L, 1f, AttachmentStatus.AVAILABLE)
        val zeroFile = AttachmentItem("m-zero", 0, AttachmentKind.FILE, "empty.bin", 0L, 1f, AttachmentStatus.AVAILABLE)
        val imageItem = AttachmentItem("m-img", 0, AttachmentKind.IMAGE, "photo.png", 20_000L, 1f, AttachmentStatus.AVAILABLE)
        val rows = persistentListOf(
            MessageItem("m-file", "Ana", false, false, UiText.Data(""), stamp, attachments = persistentListOf(fileItem)),
            MessageItem("m-zero", "Ana", false, false, UiText.Data(""), stamp + 60L, attachments = persistentListOf(zeroFile)),
            MessageItem("m-img", "Ana", false, false, UiText.Data(""), stamp + 120L, attachments = persistentListOf(imageItem))
        )
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("en"))) {
                RamfluxTheme { ChatScreen(ChatState(loaded = true, rows = rows), {}, clock = clock) }
            }
        }
        compose.waitForIdle()
        fun collectTexts(node: androidx.compose.ui.semantics.SemanticsNode): List<String> =
            node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text).orEmpty().map { it.text } +
                node.children.flatMap(::collectTexts)

        // The wider bubble cap (82 % of the timeline) makes the image taller, so the oldest row may start off screen.
        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("attachment-m-file/0"))
        val fileTexts = collectTexts(compose.onNodeWithTag("attachment-m-file/0", useUnmergedTree = true).fetchSemanticsNode())
        val fileMeta = fileTexts.firstOrNull { it.contains("Tap to download") }
        assertNotNull("Expected file meta text in $fileTexts", fileMeta)
        assertEquals("20\u00A0kB · Tap to download", fileMeta)
        assertEquals(1, Regex("20[\\s\\u00A0]*kB").findAll(fileMeta!!).count())
        compose.onNodeWithText("20\u00A0kB · Tap to download, 20\u00A0kB", useUnmergedTree = true).assertDoesNotExist()

        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("attachment-m-zero/0"))
        val zeroTexts = collectTexts(compose.onNodeWithTag("attachment-m-zero/0", useUnmergedTree = true).fetchSemanticsNode())
        assertTrue("Zero-size file should render plain Tap to download: $zeroTexts", "Tap to download" in zeroTexts)
        assertTrue("Zero-size file should not duplicate 0 B: $zeroTexts", zeroTexts.none { it.contains("0\u00A0B") })

        // Image bubble keeps size in statusText ("Tap to download, 20 kB").
        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("attachment-m-img/0"))
        compose.onNodeWithText("Tap to download, 20\u00A0kB", useUnmergedTree = true).assertExists()
    }

    @Test fun multiRowGapFillOnReopenedTimelineAutoScrollsToNewestWhenAtBottomAndPreservesScrollWhenReadingOlder() {
        fun row(index: Int) = MessageItem(
            id = "l$index",
            sender = if (index % 2 == 0) "" else "Ana",
            own = index % 2 == 0,
            deleted = false,
            content = UiText.Data("Group message seq $index with body copy."),
            sentAt = stamp + index * 60L
        )
        val actions = mutableListOf<ChatAction>()
        var state by androidx.compose.runtime.mutableStateOf(
            ChatState(
                conversationId = "group-r4",
                groupId = "group-r4",
                loaded = true,
                rows = (1..25).map(::row).toPersistentList(),
                mls = MlsChatUi()
            )
        )
        compose.setContent {
            RamfluxTheme { ChatScreen(state, actions::add, clock = clock) }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("l25", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("chat-scroll-to-bottom").assertDoesNotExist()

        // Positive control: a 5-row gap-fill batch (e.g. reopening a cached MLS group while new posts arrived)
        // must land at the newest bubble (l30) instead of remaining anchored to l25.
        compose.runOnIdle {
            state = state.copy(rows = (1..30).map(::row).toPersistentList())
        }
        compose.waitForIdle()
        compose.onNodeWithTag("l30", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("chat-scroll-to-bottom").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue("Expected Shown(l30) after auto-scroll, got $actions", actions.any { it == ChatAction.Shown("l30") })
        }

        // Negative control: when the reader scrolled up to older history, another multi-row batch must NOT yank them to bottom.
        compose.onNodeWithTag("chat-timeline").performScrollToIndex(15)
        compose.waitForIdle()
        compose.onNodeWithTag("chat-scroll-to-bottom").assertExists()
        compose.runOnIdle {
            state = state.copy(rows = (1..35).map(::row).toPersistentList())
        }
        compose.waitForIdle()
        compose.onNodeWithTag("chat-scroll-to-bottom").assertExists()
        compose.onNodeWithTag("l35", useUnmergedTree = true).assertDoesNotExist()

        // Positive control: switching to another conversation resets scroll position to the newest bubble.
        compose.runOnIdle {
            state = ChatState(
                conversationId = "group-r5",
                groupId = "group-r5",
                loaded = true,
                rows = (1..25).map(::row).toPersistentList(),
                mls = MlsChatUi()
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("l25", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("chat-scroll-to-bottom").assertDoesNotExist()
    }

    @Test fun emptyTimelineShowsCalmTitleForBackpressureWhilePreservingUnableToContinueForFatalErrors() {
        var state by androidx.compose.runtime.mutableStateOf(
            ChatState(
                conversationId = "group-bp",
                groupId = "group-bp",
                problem = uiText(org.ramflux.core.designsystem.R.string.failure_sync_busy),
                mls = MlsChatUi()
            )
        )
        val actions = mutableListOf<ChatAction>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("en"))) {
                RamfluxTheme { ChatScreen(state, actions::add, clock = clock) }
            }
        }
        compose.waitForIdle()

        // Positive control: backpressure renders calm title + busy-sync sentence + Try again (never "Unable to continue").
        compose.onNodeWithText("Syncing is busy").assertExists()
        compose.onNodeWithText("Syncing is busy right now. Try again in a moment.").assertExists()
        compose.onNodeWithText("Unable to continue").assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { assertEquals(ChatAction.Refresh, actions.last()) }

        // Negative control: generic/fatal errors keep "Unable to continue" + generic sentence.
        compose.runOnIdle {
            state = state.copy(problem = uiText(org.ramflux.core.designsystem.R.string.failure_generic))
        }
        compose.waitForIdle()
        compose.onNodeWithText("Unable to continue").assertExists()
        compose.onNodeWithText("Something went wrong. Try again.").assertExists()
        compose.onNodeWithText("Syncing is busy").assertDoesNotExist()
    }

    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    @Test
    fun dmHeaderFitsNineToFourteenCharTitlesWithoutTruncationAt360dpWhileLongTitleEllipsizesSafely() {
        fun titleLayout(): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            val action = compose.onNodeWithTag("chat-header-title", useUnmergedTree = true)
                .fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)
            checkNotNull(action).action?.invoke(results)
            return results.single()
        }

        var peerTitle by androidx.compose.runtime.mutableStateOf("QA-Bot-R4")
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("en"))) {
                RamfluxTheme {
                    Box(Modifier.width(360.dp).testTag("dm-header-frame")) {
                        ChatScreen(
                            ChatState(
                                conversationId = "dm-1",
                                title = UiText.Data(peerTitle),
                                loaded = true,
                                rows = persistentListOf(message("m1", "Hello"))
                            ),
                            {},
                            clock = clock,
                            showDetails = true,
                            showCall = true,
                            showVideoCall = true
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        val frame = compose.onNodeWithTag("dm-header-frame").fetchSemanticsNode().boundsInRoot

        // Positive control 1: 9-char "QA-Bot-R4" renders untruncated on 360dp with Voice + Video + More.
        assertFalse("QA-Bot-R4 must not truncate on 360dp", titleLayout().hasVisualOverflow)
        for (label in listOf("Navigate up", "Call", "Video call", "More")) {
            val node = compose.onNodeWithContentDescription(label, useUnmergedTree = true)
            node.assertExists().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            val bounds = node.fetchSemanticsNode().boundsInRoot
            assertTrue("$label left=${bounds.left} must stay inside frame=$frame", bounds.left >= frame.left)
            assertTrue("$label right=${bounds.right} must stay inside frame=$frame", bounds.right <= frame.right)
        }

        // Positive control 2: 14-char title fits cleanly on 360dp without premature truncation.
        compose.runOnIdle { peerTitle = "QA-Bot-R4-Test" }
        compose.waitForIdle()
        assertFalse("14-char title must not truncate on 360dp", titleLayout().hasVisualOverflow)

        // Negative control: 60-char title ellipsizes cleanly without pushing trailing action buttons off-screen.
        compose.runOnIdle { peerTitle = "VeryLongContactDisplayNameThatExceedsTheTopAppBarWidthBudget" }
        compose.waitForIdle()
        assertTrue("60-char title must ellipsize on 360dp", titleLayout().hasVisualOverflow)
        for (label in listOf("Call", "Video call", "More")) {
            val bounds = compose.onNodeWithContentDescription(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("$label must remain on-screen: $bounds in $frame", bounds.left >= frame.left && bounds.right <= frame.right)
        }
    }

    @Test fun shownSkipsQueuedLocalSendAndDispatchesNewestConfirmedServiceRow() {
        val actions = mutableListOf<ChatAction>()
        val rows = persistentListOf(
            MessageItem(
                id = "l8",
                sender = "Peer",
                own = false,
                deleted = false,
                content = UiText.Data("Hello group"),
                sentAt = stamp
            ),
            MessageItem(
                id = "g10:JOINED",
                sender = "",
                own = false,
                deleted = false,
                content = UiText.Empty,
                sentAt = null,
                service = true,
                line = GroupLine.Joined(GroupName("Bob", false), 0)
            ),
            MessageItem(
                id = "u-queued-1",
                sender = "",
                own = true,
                deleted = false,
                content = UiText.Data("Waiting to send"),
                sentAt = stamp + 5L,
                delivery = null,
                groupDelivery = GroupDelivery(GroupDeliveryKind.QUEUED, GroupReason.WAITING)
            )
        )
        compose.setContent {
            RamfluxTheme {
                ChatScreen(
                    ChatState(
                        conversationId = "g-1",
                        groupId = "g-1",
                        loaded = true,
                        rows = rows,
                        mls = MlsChatUi()
                    ),
                    actions::add,
                    clock = clock
                )
            }
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue("Expected Shown(g10:JOINED), got $actions", actions.any { it == ChatAction.Shown("g10:JOINED") })
            assertFalse("Queued local send must not shadow confirmed row in Shown", actions.any { it == ChatAction.Shown("u-queued-1") })
        }
    }
}
