// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdversarialUiEpochAndThemeTest {

    @get:Rule
    val compose = createComposeRule()

    private val fixedClock = Clock.fixed(Instant.ofEpochSecond(1_766_500_000L), ZoneOffset.UTC)

    @Test
    fun emptyGroupTimestampZeroRowsAndCjkEmojiRenderSafelyInLightAndDarkWithout1970Headers() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val sendHold = CompletableDeferred<Unit>()
            val repo = object : MlsGroupRepository by UnavailableMlsGroups {
                override suspend fun info(account: String, groupId: String) = ClientResult.Ready(
                    MlsGroup(
                        groupId = groupId,
                        name = "Epoch Zero Group",
                        members = 2L,
                        agents = 0L,
                        approval = false,
                        myRole = MlsGroupRole.MEMBER,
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
                        lastActivityAt = 0L,
                        unread = 0L,
                        unreadMentions = 0L,
                        readLogSeq = 1L,
                        lastPost = null
                    )
                )

                override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                    ClientResult.Ready(
                        MlsGroupHistory(
                            posts = listOf(
                                MlsGroupPost(
                                    logSeq = 1L,
                                    postId = "p-zero",
                                    author = MlsGroupAuthor("peer", "Peer", aiFlag = false, isMe = false),
                                    appendedAt = 0L,
                                    kind = MlsGroupPostKind.TEXT,
                                    text = "Posted with appendedAt=0",
                                    replyTo = null,
                                    mentions = emptyList(),
                                    state = MlsGroupPostState.Sent(1L),
                                    changes = emptyList(),
                                    settingsName = null,
                                    settingsApproval = null,
                                    by = null
                                )
                            ),
                            floorLogSeq = 1L,
                            lastLogSeq = 1L,
                            more = false
                        )
                    )

                override suspend fun send(
                    account: String,
                    groupId: String,
                    text: String,
                    replyTo: String?,
                    mentions: List<String>
                ): ClientResult<MlsGroupSend> {
                    sendHold.await()
                    return ClientResult.Ready(MlsGroupSend("p-pending", MlsGroupPostState.Sent(2L)))
                }
            }
            val session = MlsGroupSession(repo, scope, clock = { 0L })
            val mlsVm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { 0L })
            val collectJob = scope.launch { mlsVm.state.collect() }
            mlsVm.onAction(ChatAction.Load("a", "g-zero", "g-zero", "Epoch Zero Group"))
            mlsVm.onAction(ChatAction.Draft("MLS pending timestamp 0"))
            mlsVm.onAction(ChatAction.Send)
            compose.waitForIdle()
            val mappedRows = mlsVm.state.value.rows
            assertTrue(
                "MLS rows with 0L timestamps must produce null sentAt",
                mappedRows.isNotEmpty() && mappedRows.all { it.sentAt == null }
            )
            collectJob.cancel()

            var dark by mutableStateOf(false)
            var screenState by mutableStateOf(
                ChatState(
                    conversationId = "g-empty",
                    groupId = "g-empty",
                    title = UiText.Data("Empty MLS Group"),
                    loaded = true,
                    canSend = true,
                    rows = persistentListOf(),
                    mls = MlsChatUi()
                )
            )

            compose.setContent {
                RamfluxTheme(dark = dark) {
                    ChatScreen(state = screenState, onAction = {}, clock = fixedClock)
                }
            }

            for (isDark in listOf(false, true)) {
                dark = isDark
                compose.waitForIdle()
                assertNo1970InTree()
            }

            val mixedRows = persistentListOf<TimelineItem>(
                CallItem(id = "call-zero", sentAt = 0L, own = false),
                MessageItem(
                    id = "local:zero",
                    sender = "",
                    own = true,
                    deleted = false,
                    content = UiText.Data("Pending zero-epoch DM"),
                    sentAt = 0L,
                    delivery = LocalDelivery.SENDING
                ),
                mappedRows.first(),
                MessageItem(
                    id = "wire-cjk",
                    sender = "QA-B",
                    own = false,
                    deleted = false,
                    content = UiText.Data("你好 🚀 ？？？"),
                    sentAt = 1_766_400_000L
                )
            )
            screenState = ChatState(
                conversationId = "g-live",
                groupId = "g-live",
                title = UiText.Data("MLS Large Group"),
                loaded = true,
                canSend = true,
                draft = "@QA",
                draftCursor = 3,
                rows = mixedRows,
                mls = MlsChatUi(
                    mention = MentionSheet(
                        rows = persistentListOf(MentionRow("qa-b-anchor", "QA-B", ai = false)),
                        loading = false,
                        hasMore = false
                    )
                )
            )

            for (isDark in listOf(false, true)) {
                dark = isDark
                compose.waitForIdle()
                assertNo1970InTree()
                compose.onNodeWithText("你好 🚀 ？？？").assertIsDisplayed()
                compose.onNodeWithTag("mls-mention-overlay").assertIsDisplayed()
                val bounds = compose.onNodeWithText("你好 🚀 ？？？").fetchSemanticsNode().boundsInRoot
                assertTrue(bounds.width > 0f && bounds.height > 0f)
            }
        } finally {
            scope.cancel()
        }
    }

    private fun assertNo1970InTree() {
        val allNodes = compose.onAllNodes(SemanticsMatcher("any") { true }).fetchSemanticsNodes()
        for (node in allNodes) {
            val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            val desc = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            for (value in texts + desc) {
                assertFalse("epoch-0 leak rendered 1970 in UI: '$value'", value.contains("1970") || value.contains("1/1/70"))
            }
        }
    }
}
