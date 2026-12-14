// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.*
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R

/**
 * One outbox, one gate: a send blocked by an identity review is never sent or resent by an automatic path (timed retries,
 * the queued resend when sending becomes available, the unlock pass's resume of paused uploads, the commit point, Resume),
 * and the person's resend of a blocked media send takes a new key only through the new-key procedure.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatBlockedSendGateTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }
        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private class Identity(var state: IdentityState) : ContactIdentityRepository {
        override suspend fun identity(account: String, contact: String): ClientResult<Pair<IdentityState, IdentityChange?>> =
            ClientResult.Ready(state to IdentityChange("peer", null, "old", "a1", null, 0L).takeIf { state == IdentityState.CHANGED })
        override suspend fun security(account: String, conversation: String): ClientResult<ConversationSecurity> =
            ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
        override suspend fun accept(account: String, contact: String, newAnchor: String): AcceptOutcome = AcceptOutcome.Accepted
        override fun changes(account: String): Flow<IdentitySignal> = emptyFlow()
    }

    private class Chat(
        val vm: ChatViewModel,
        val history: FakeChatHistory,
        val media: FakeChatMedia,
        val outbox: FakeChatOutbox,
        val session: FakeChatSession,
        val identity: Identity
    )

    private val review = ClientProblem(ClientFailureKind.FAILED, 4, ClientOutcome.REFUSED, statusName = SendBlock.IDENTITY_CHANGE_PENDING)

    private fun TestScope.chat(
        state: IdentityState = IdentityState.CHANGED,
        outbox: FakeChatOutbox = FakeChatOutbox(),
        media: FakeChatMedia = FakeChatMedia(),
        stager: FakeChatStager = FakeChatStager()
    ): Chat {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader(null, peer = "peer"))
        }
        val session = FakeChatSession()
        val identity = Identity(state)
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, stager,
            MediaTransfers(media, session, backgroundScope, outbox), FakeChatCards(), ChatOutboxCoordinator(outbox, backgroundScope),
            identity
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        vm.onAction(ChatAction.Load("a", "c"))
        runCurrent()
        return Chat(vm, history, media, outbox, session, identity)
    }

    /** The one local send row (service lines such as "identity accepted" are left out). */
    private fun Chat.row() = vm.state.value.rows.filterIsInstance<MessageItem>().single { !it.service }

    private fun stagedFile(dir: java.io.File) = FakeChatStager().apply { directory = dir }

    private fun <T> withDirectory(block: (java.io.File) -> T): T {
        val dir = java.nio.file.Files.createTempDirectory("blocked-gate").toFile()
        return try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aBlockedMediaSendIsNotRetriedByTheTimedRetries() = withDirectory { dir ->
        runTest(timeout = 5.seconds) {
            // The refusal also reads as "another run of the key is admitted", which without the block waits and asks again.
            val media = FakeChatMedia().apply {
                sendResult = ClientResult.Failed(review.copy(outcome = ClientOutcome.NONE, check = "OperationReconciliationRequired"))
            }
            val chat = chat(media = media, stager = stagedFile(dir))
            chat.vm.onAction(ChatAction.Picked(listOf("content://photo"), PickSource.CAMERA))
            runCurrent()
            chat.vm.onAction(ChatAction.PreviewSend)
            runCurrent()
            assertEquals(1, media.operations.size)
            assertEquals(LocalDelivery.FAILED, chat.row().delivery)
            assertTrue(chat.outbox.stored["a/c"].orEmpty().single().blocked)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("no timed retry sends a blocked send", 1, media.operations.size)
            assertEquals(LocalDelivery.FAILED, chat.row().delivery)
        }
    }

    @Test fun aStoredBlockedMediaSendIsNotSentWhenSendingBecomesAvailableNorByResume() = withDirectory { dir ->
        runTest(timeout = 5.seconds) {
            val file = java.io.File(dir, "photo.jpg").apply { writeText("x") }
            val outbox = FakeChatOutbox().apply {
                stored["a/c"] = listOf(
                    QueuedSend(
                        "local:op-b", "op-b", "", 1, media = listOf(QueuedMedia(file.path, "photo.jpg", "image/jpeg")),
                        prepares = listOf("p-b"), generations = listOf(1), body = "{}", blocked = true
                    )
                )
            }
            val chat = chat(outbox = outbox)
            runCurrent()
            assertEquals("restore and the queued resend send nothing", 0, chat.media.operations.size)
            assertEquals(LocalDelivery.FAILED, chat.row().delivery)
            assertFalse(chat.vm.state.value.queued)
            // Resume is the person's tap, but it goes through the review check: while the identity is changed nothing goes.
            chat.vm.onAction(ChatAction.ResumeTransfer(chat.row().attachments.single().key))
            runCurrent()
            assertEquals(0, chat.media.operations.size)
            assertTrue(chat.vm.state.value.sendBlocked)
            assertTrue(outbox.stored["a/c"].orEmpty().single().blocked)
        }
    }

    @Test fun theUnlockPassDoesNotResumeTheUploadOfABlockedSend() = withDirectory { dir ->
        runTest(timeout = 5.seconds) {
            val media = FakeChatMedia().apply { sendResult = ClientResult.Failed(review) }
            // The outbox keeps its held index from the stored rows, as the sealed store does.
            val chat = chat(outbox = FakeChatOutbox().apply { heldFromRows = true }, media = media, stager = stagedFile(dir))
            chat.vm.onAction(ChatAction.Picked(listOf("content://photo"), PickSource.CAMERA))
            runCurrent()
            chat.vm.onAction(ChatAction.PreviewSend)
            runCurrent()
            val prepare = "p-" + media.operations.single()
            assertTrue(chat.outbox.stored["a/c"].orEmpty().single().blocked)
            // The SDK lists the blocked send's prepare and another paused upload when the account opens again.
            media.listed = setOf(prepare, "p-other")
            chat.session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED, appLockAccount = "a")
            runCurrent()
            chat.session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.OPEN, shownAccount = "a")
            runCurrent()
            assertEquals("only the other upload is resumed", listOf("p-other"), media.resumedListed)
            assertEquals(1, media.operations.size)
        }
    }

    @Test fun theCommitPointRefusesAnEntryBlockedMeanwhile() = withDirectory { dir ->
        runTest(timeout = 5.seconds) {
            val media = FakeChatMedia().apply { prepareGate = CompletableDeferred() }
            val chat = chat(state = IdentityState.VERIFIED, media = media, stager = stagedFile(dir))
            chat.vm.onAction(ChatAction.Picked(listOf("content://photo"), PickSource.CAMERA))
            runCurrent()
            chat.vm.onAction(ChatAction.PreviewSend)
            runCurrent()
            // The block reaches the stored entry while its prepares are still being made.
            chat.outbox.stored["a/c"] = chat.outbox.stored["a/c"].orEmpty().map { it.copy(blocked = true) }
            media.prepareGate?.complete(Unit)
            runCurrent()
            assertEquals("no conversation.send under a blocked entry", emptyList<String>(), media.requests)
            assertTrue(chat.outbox.stored["a/c"].orEmpty().single().let { it.blocked && !it.issued })
            assertEquals(LocalDelivery.FAILED, chat.row().delivery)
        }
    }

    /** A media send refused for the review, then the review settles and the person taps Retry. */
    private fun TestScope.blockedThenRetried(dir: java.io.File, decision: NewKey): Chat {
        val media = FakeChatMedia().apply { sendResult = ClientResult.Failed(review) }
        val chat = chat(media = media, stager = stagedFile(dir))
        chat.vm.onAction(ChatAction.Picked(listOf("content://photo"), PickSource.CAMERA))
        runCurrent()
        chat.vm.onAction(ChatAction.PreviewSend)
        runCurrent()
        assertTrue(chat.outbox.stored["a/c"].orEmpty().single().blocked)
        // The person reviews and accepts the change; the status then reads verified.
        chat.identity.state = IdentityState.VERIFIED
        chat.vm.onAction(ChatAction.ReviewIdentity)
        runCurrent()
        chat.vm.onAction(ChatAction.AcceptIdentity)
        runCurrent()
        assertEquals(IdentityState.VERIFIED, chat.vm.state.value.identityState)
        media.sendResult = ClientResult.Ready(SendReceipt("media"))
        media.retire = decision
        chat.vm.onAction(ChatAction.Retry(chat.row().id))
        runCurrent()
        return chat
    }

    @Test fun aBlockedMediaResendWhosePreparesMayHaveLeftStaysStoppedUnderItsKey() = withDirectory { dir ->
        runTest(timeout = 5.seconds) {
            val chat = blockedThenRetried(dir, NewKey.STAY)
            val first = chat.media.operations.single()
            assertEquals("the new-key procedure ran on the old prepares", listOf(listOf("p-$first")), chat.media.retired)
            assertEquals("no send under any new key", listOf(first), chat.media.operations)
            assertEquals(uiText(R.string.chat_media_send_stopped), chat.row().failure)
            val stored = chat.outbox.stored["a/c"].orEmpty().single()
            assertEquals(first, stored.operation)
            assertTrue(stored.stopped)
        }
    }

    @Test fun aBlockedMediaResendWithAnUnknownNewKeyAnswerSendsNothingAndStaysBlocked() = withDirectory { dir ->
        runTest(timeout = 5.seconds) {
            val chat = blockedThenRetried(dir, NewKey.UNKNOWN)
            assertEquals(1, chat.media.operations.size)
            assertEquals(LocalDelivery.FAILED, chat.row().delivery)
            assertTrue(chat.outbox.stored["a/c"].orEmpty().single().blocked)
        }
    }

    @Test fun aBlockedMediaResendWithAFencedProofGoesOnceUnderANewKey() = withDirectory { dir ->
        runTest(timeout = 5.seconds) {
            val chat = blockedThenRetried(dir, NewKey.ALLOWED)
            assertEquals(2, chat.media.operations.size)
            assertEquals(2, chat.media.operations.toSet().size)
            // The refused request under the old key, then one request under the new key; the old key never goes again.
            assertEquals(chat.media.operations, chat.media.requests)
            assertTrue("the delivered entry left the outbox", chat.outbox.stored["a/c"].isNullOrEmpty())
        }
    }

    @Test fun aBlockedIssuedMediaSendCanStillBeDeletedForEveryone() = withDirectory { dir ->
        runTest(timeout = 5.seconds) {
            val media = FakeChatMedia().apply {
                sendResult = ClientResult.Failed(review)
                deleteEnd = { DeleteEnd.NEVER_DELIVERED }
            }
            val chat = chat(media = media, stager = stagedFile(dir))
            chat.vm.onAction(ChatAction.Picked(listOf("content://photo"), PickSource.CAMERA))
            runCurrent()
            chat.vm.onAction(ChatAction.PreviewSend)
            runCurrent()
            val operation = media.operations.single()
            chat.vm.onAction(ChatAction.CancelTransfer(chat.row().attachments.single().key))
            runCurrent()
            assertEquals(chat.row().id, chat.vm.state.value.cancelSend)
            chat.vm.onAction(ChatAction.ConfirmCancelSend)
            runCurrent()
            assertEquals("the delete runs under the blocked key", listOf(operation), media.ran.map { it.operation })
            assertEquals("no key is minted or delivered", listOf(operation), media.operations)
            assertTrue(chat.outbox.stored["a/c"].isNullOrEmpty())
        }
    }
}
