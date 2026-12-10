// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.*
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.cards.CardLifecycle
import org.ramflux.data.cards.CardState
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.kit.KitHomeIndicator
import org.ramflux.designsystem.kit.KitStatusBar
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R
import org.ramflux.testing.fixtures.ChatBoards
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * One parameter matrix for the chat screen: width x theme x state x locale x font scale. The board state
 * reproduces MOB-B02 (fX3lF) from the shared board fixture at the 393 x 852 design frame with the system bars drawn by the kit; the
 * actions state reproduces MOB-B03 (FfJ3N). ar-XB is the right-to-left pseudo-locale and en-XA the expanded one.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1000dp-h1200dp-mdpi")
class ChatScreenshotTest(
    private val width: Int,
    private val dark: Boolean,
    private val kind: String,
    private val localeTag: String,
    private val fontScale: Float
) {
    @get:Rule val compose = createComposeRule()
    companion object {
        private val locales = listOf("en", "zh-CN", "en-XA", "ar-XB")
        private val kinds =
            listOf(
                "loading", "error", "empty", "rows", "group", "bidi", "board", "actions", "outbox", "media", "album", "gallery", "cards",
                "downloads", "download-files", "download-ends", "download-single", "uploads", "upload-files", "unsent",
                "album-transfer", "album-paused", "delete-picture", "delete-album", "send-stopped", "viewer-error", "cancelled-picture"
            )

        /** Media transfer states also captured in the dark theme at 360 dp, at 100 % and 200 % text. */
        private val darkMedia =
            listOf(
                "downloads", "download-files", "download-ends", "uploads", "upload-files", "album-transfer", "album-paused",
                "delete-picture", "delete-album", "send-stopped", "unsent", "cancelled-picture"
            )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-dark{1}-{2}-locale{3}-font{4}")
        fun cases(): List<Array<Any>> {
            val light = listOf(360, 393, 700).flatMap { width -> kinds.map { arrayOf<Any>(width, false, it, 1f) } }
            val dark = kinds.map { arrayOf<Any>(393, true, it, 1f) }
            val large = listOf(
                "rows", "bidi", "board", "actions", "outbox", "downloads", "download-files", "uploads", "upload-files", "album-transfer",
                "album-paused", "delete-picture", "delete-album", "send-stopped", "viewer-error", "cancelled-picture", "unsent"
            ).map { arrayOf<Any>(360, false, it, 2f) }
            val darkSmall = darkMedia.flatMap { listOf(arrayOf<Any>(360, true, it, 1f), arrayOf<Any>(360, true, it, 2f)) }
            // The real cancel-send and Remove confirmations over the chat, at the narrowest phone width.
            val dialog = listOf("cancel-dialog", "remove-dialog", "delete-everyone-dialog", "delete-me-dialog").flatMap { dialog ->
                listOf(false, true).flatMap { theme -> listOf(1f, 2f).map { arrayOf<Any>(320, theme, dialog, it) } }
            }
            return (light + dark + large + darkSmall + dialog).flatMap { row ->
                locales.map { tag ->
                    arrayOf(
                        row[0],
                        row[1],
                        row[2],
                        tag,
                        row[3]
                    )
                }
            }
        }

        private val clock = ChatBoards.clock
        private fun at(hour: Int, minute: Int, daysAgo: Long = 0) = ChatBoards.at(hour, minute, daysAgo)
    }

    @Test fun screen() {
        val state = when (kind) {
            "loading" -> ChatState(loading = true)
            "error" -> ChatState(problem = uiText(R.string.ui_unable_to_continue))
            "empty" -> ChatState(loaded = true, title = UiText.Data("Project"))
            "board", "actions" -> ChatBoards.conversation(selected = kind == "actions")
            // Media M1 states; there is no media board yet, so this follows the file bubble of MOB-B02.
            "media" -> ChatState(
                conversationId = "conversation-id",
                title = UiText.Data("Project"),
                loaded = true,
                rows = persistentListOf(
                    MessageItem(
                        "p",
                        "Peer",
                        false,
                        false,
                        UiText.Data(""),
                        at(10, 20),
                        attachments = persistentListOf(
                            AttachmentItem("p", 0, AttachmentKind.IMAGE, "photo.jpg", 2_400_000, 4f / 3f, AttachmentStatus.AVAILABLE),
                            AttachmentItem(
                                "p",
                                1,
                                AttachmentKind.FILE,
                                "Quarterly report\u202Efdp.exe",
                                48_000,
                                4f / 3f,
                                AttachmentStatus.EXPIRED
                            )
                        )
                    ),
                    MessageItem(
                        "q",
                        "Self",
                        true,
                        false,
                        UiText.Data("Slides attached."),
                        at(10, 22),
                        receipt = Receipt.DELIVERED,
                        attachments = persistentListOf(
                            AttachmentItem("q", 0, AttachmentKind.FILE, "slides.pdf", 1_200_000, 4f / 3f, AttachmentStatus.LOADING)
                        )
                    )
                )
            )
            // Media M2: an album of four pictures and a video (no board yet; follows the media bubble).
            "album" -> ChatState(
                conversationId = "conversation-id",
                title = UiText.Data("Project"),
                loaded = true,
                rows = persistentListOf(
                    MessageItem(
                        "album",
                        "Peer",
                        false,
                        false,
                        UiText.Data("Photos from the offsite."),
                        at(10, 20),
                        attachments = (0 until 4).map { index ->
                            AttachmentItem(
                                "album",
                                index,
                                if (index == 3) AttachmentKind.VIDEO else AttachmentKind.IMAGE,
                                "photo-$index.jpg",
                                1_800_000L + index,
                                if (index % 2 == 0) 4f / 3f else 3f / 4f,
                                if (index == 1) AttachmentStatus.LOADING else AttachmentStatus.AVAILABLE
                            )
                        }.let { persistentListOf<AttachmentItem>().addAll(it) }
                    )
                )
            )
            // Downloads: a video not downloaded yet with its declared length and size, and a video playable at 40 %.
            "downloads" -> transfers(
                MessageItem(
                    "d1",
                    "Peer",
                    false,
                    false,
                    UiText.Data(""),
                    at(10, 20),
                    attachments = persistentListOf(
                        AttachmentItem(
                            "d1",
                            0,
                            AttachmentKind.VIDEO,
                            "clip.mp4",
                            48_000_000,
                            16f / 9f,
                            AttachmentStatus.AVAILABLE,
                            durationMs = 95_000
                        )
                    )
                ),
                MessageItem(
                    "d3",
                    "Peer",
                    false,
                    false,
                    UiText.Data(""),
                    at(10, 21),
                    attachments = persistentListOf(
                        AttachmentItem(
                            "d3", 0, AttachmentKind.VIDEO, "talk.mp4", 120_000_000, 16f / 9f, AttachmentStatus.LOADING,
                            progress = .4f, durationMs = 1_830_000, playable = true
                        )
                    )
                )
            )
            // A paused picture download, then file rows: one downloading at 12 % with its ring, one waiting.
            "download-files" -> transfers(
                MessageItem(
                    "d5",
                    "Peer",
                    false,
                    false,
                    UiText.Data(""),
                    at(10, 22),
                    attachments = persistentListOf(
                        AttachmentItem(
                            "d5",
                            0,
                            AttachmentKind.IMAGE,
                            "photo.jpg",
                            6_400_000,
                            4f / 3f,
                            AttachmentStatus.PAUSED,
                            progress = .55f
                        )
                    )
                ),
                MessageItem(
                    "df",
                    "Peer",
                    false,
                    false,
                    UiText.Data(""),
                    at(10, 23),
                    attachments = persistentListOf(
                        AttachmentItem(
                            "df",
                            0,
                            AttachmentKind.FILE,
                            "dataset.zip",
                            300_000_000,
                            4f / 3f,
                            AttachmentStatus.LOADING,
                            progress = .12f
                        ),
                        AttachmentItem("df", 1, AttachmentKind.FILE, "notes.pdf", 900_000, 4f / 3f, AttachmentStatus.WAITING)
                    )
                )
            )
            // Single pictures that ended: download failed, no longer available, removed by sender.
            "download-single" -> transfers(
                *listOf(AttachmentStatus.FAILED, AttachmentStatus.EXPIRED, AttachmentStatus.REVOKED).mapIndexed { index, status ->
                    MessageItem(
                        "end$index",
                        "Peer",
                        false,
                        false,
                        UiText.Data(""),
                        at(10, 20 + index),
                        attachments = persistentListOf(
                            AttachmentItem("end$index", 0, AttachmentKind.IMAGE, "photo.jpg", 1_000_000, 2f, status)
                        )
                    )
                }.toTypedArray()
            )
            // Download ends: failed verification, an album with an expired and a removed tile, not on this device.
            "download-ends" -> transfers(
                MessageItem(
                    "e",
                    "Peer",
                    false,
                    false,
                    UiText.Data(""),
                    at(10, 20),
                    attachments = persistentListOf(
                        AttachmentItem(
                            "e",
                            0,
                            AttachmentKind.VIDEO,
                            "clip.mp4",
                            48_000_000,
                            16f / 9f,
                            AttachmentStatus.FAILED,
                            note = uiText(R.string.chat_media_integrity_failed)
                        )
                    )
                ),
                MessageItem(
                    "f",
                    "Peer",
                    false,
                    false,
                    UiText.Data(""),
                    at(10, 21),
                    attachments = persistentListOf(
                        AttachmentItem("f", 0, AttachmentKind.IMAGE, "a.jpg", 1_000_000, 1f, AttachmentStatus.EXPIRED),
                        AttachmentItem("f", 1, AttachmentKind.IMAGE, "b.jpg", 1_000_000, 1f, AttachmentStatus.REVOKED)
                    )
                ),
                MessageItem(
                    "g",
                    "Peer",
                    false,
                    false,
                    UiText.Data(""),
                    at(10, 22),
                    attachments = persistentListOf(
                        AttachmentItem(
                            "g",
                            0,
                            AttachmentKind.VIDEO,
                            "c.mp4",
                            2_000_000,
                            4f / 3f,
                            AttachmentStatus.NOT_ON_DEVICE,
                            durationMs = 12_000
                        )
                    )
                )
            )
            // Uploads: a video preparing at 30 %, a picture sending at 60 %.
            "uploads" -> transfers(
                MessageItem(
                    "local:s1",
                    "",
                    true,
                    false,
                    UiText.Data(""),
                    at(10, 20),
                    delivery = LocalDelivery.SENDING,
                    attachments = persistentListOf(
                        AttachmentItem(
                            "local:s1",
                            0,
                            AttachmentKind.VIDEO,
                            "VID_1.mp4",
                            40_000_000,
                            16f / 9f,
                            AttachmentStatus.PREPARING,
                            progress = .3f
                        )
                    )
                ),
                MessageItem(
                    "local:s2",
                    "",
                    true,
                    false,
                    UiText.Data("From the offsite"),
                    at(10, 21),
                    delivery = LocalDelivery.SENDING,
                    attachments = persistentListOf(
                        AttachmentItem(
                            "local:s2",
                            0,
                            AttachmentKind.IMAGE,
                            "IMG_2.jpg",
                            3_000_000,
                            4f / 3f,
                            AttachmentStatus.SENDING,
                            progress = .6f
                        )
                    )
                )
            )
            // File sends: sending at 12 %, paused at 45 %, cancelled, deleting for everyone, and a delete that did not go through.
            "upload-files" -> transfers(
                *listOf(
                    Triple(AttachmentStatus.SENDING, .12f, LocalDelivery.SENDING),
                    Triple(AttachmentStatus.PAUSED, .45f, LocalDelivery.QUEUED),
                    Triple(AttachmentStatus.CANCELLED, null, LocalDelivery.FAILED),
                    Triple(AttachmentStatus.DELETING, null, LocalDelivery.SENDING),
                    Triple(AttachmentStatus.DELETE_FAILED, null, LocalDelivery.FAILED)
                ).mapIndexed { index, (status, progress, delivery) ->
                    MessageItem(
                        "local:f$index",
                        "",
                        true,
                        false,
                        UiText.Data(""),
                        at(10, 20 + index),
                        delivery = delivery,
                        attachments = persistentListOf(
                            AttachmentItem(
                                "local:f$index",
                                0,
                                AttachmentKind.FILE,
                                "archive-$index.zip",
                                120_000_000,
                                4f / 3f,
                                status,
                                progress = progress
                            )
                        ),
                        failure = if (status == AttachmentStatus.DELETE_FAILED) uiText(R.string.chat_delete_everyone_failed) else null,
                        failureDetail = if (status == AttachmentStatus.DELETE_FAILED) {
                            uiText(
                                R.string.chat_delete_everyone_maybe_reached
                            )
                        } else {
                            null
                        },
                        local = when (status) {
                            AttachmentStatus.CANCELLED -> LocalRow.CANCELLED
                            AttachmentStatus.DELETING -> LocalRow.DELETING
                            AttachmentStatus.DELETE_FAILED -> LocalRow.UNDECIDED
                            else -> LocalRow.SENT_MAYBE
                        }
                    )
                }.toTypedArray()
            )
            // A picture being deleted for everyone, and one whose delete could not be decided (Retry, Remove).
            "delete-picture" -> transfers(
                deleting("local:d0", 1, AttachmentStatus.DELETING, at(10, 20)),
                deleting("local:d1", 1, AttachmentStatus.DELETE_FAILED, at(10, 21), undecided = true)
            )
            // Remove from this phone, asked first: over an undecided delete for everyone.
            "remove-dialog" -> transfers(
                deleting("local:d1", 1, AttachmentStatus.DELETE_FAILED, at(10, 21), undecided = true)
            ).copy(removeSend = "local:d1")
            // Sends cancelled before their request left: neutral, the picture dimmed under "Cancelled", Send again and
            // Delete; one with a caption (no red border), one whose cancel could not be stored (no Send again).
            "cancelled-picture" -> transfers(
                cancelled("local:c0", "From the offsite", at(10, 20)),
                cancelled("local:c1", "", at(10, 21)),
                cancelled("local:c2", "", at(10, 22)).copy(canRetry = false)
            )
            // A send the phone stopped without proof that it never left: "Sending stopped.", Delete for everyone and Remove.
            "send-stopped" -> transfers(
                MessageItem(
                    "local:st",
                    "",
                    true,
                    false,
                    UiText.Data("From the offsite"),
                    at(10, 20),
                    delivery = LocalDelivery.FAILED,
                    attachments = persistentListOf(
                        AttachmentItem(
                            "local:st",
                            0,
                            AttachmentKind.IMAGE,
                            "IMG_1.jpg",
                            2_000_000,
                            4f / 3f,
                            AttachmentStatus.STOPPED,
                            localPath = picture(0)
                        )
                    ),
                    failure = uiText(R.string.chat_media_send_stopped),
                    failureDetail = uiText(R.string.chat_delete_everyone_maybe_reached),
                    local = LocalRow.STOPPED
                )
            )
            // The same on an album: deleting, and not deleted with its id known (Retry, Remove; no second line).
            "delete-album" -> transfers(
                deleting("local:a0", 3, AttachmentStatus.DELETING, at(10, 20)),
                deleting("local:a1", 4, AttachmentStatus.DELETE_FAILED, at(10, 21))
            )
            // The real confirmations of Delete for everyone and Delete for me on a message, over the chat.
            "delete-everyone-dialog" -> ChatState().copy(confirmDelete = DeleteConfirm("m", org.ramflux.data.MessageDeleteScope.EVERYONE))
            "delete-me-dialog" -> ChatState().copy(confirmDelete = DeleteConfirm("m", org.ramflux.data.MessageDeleteScope.LOCAL))
            // The real confirmation of a cancel while sending, over the chat.
            "cancel-dialog" -> transfers(
                MessageItem(
                    "local:s2",
                    "",
                    true,
                    false,
                    UiText.Data("From the offsite"),
                    at(10, 21),
                    delivery = LocalDelivery.SENDING,
                    attachments = persistentListOf(
                        AttachmentItem(
                            "local:s2",
                            0,
                            AttachmentKind.IMAGE,
                            "IMG_2.jpg",
                            3_000_000,
                            4f / 3f,
                            AttachmentStatus.SENDING,
                            progress = .6f
                        )
                    )
                )
            ).copy(cancelSend = "local:s2")
            // Not sent, with the reason from the refusal table; the other person is named where known.
            "unsent" -> transfers(
                *listOf(
                    uiText(R.string.chat_media_peer_upgrade_named, UiText.Data("Project")),
                    uiText(R.string.chat_media_recipient_limit_count, UiText.Number(64)),
                    uiText(R.string.chat_media_manifest_too_large),
                    uiText(R.string.chat_media_quota_exceeded)
                ).mapIndexed { index, note ->
                    MessageItem(
                        "local:u$index",
                        "",
                        true,
                        false,
                        UiText.Data(""),
                        at(10, 20 + index),
                        delivery = LocalDelivery.FAILED,
                        attachments = persistentListOf(
                            AttachmentItem(
                                "local:u$index",
                                0,
                                AttachmentKind.FILE,
                                "report-$index.pdf",
                                2_000_000,
                                4f / 3f,
                                AttachmentStatus.UNSENT,
                                note = note
                            )
                        )
                    )
                }.toTypedArray()
            )
            // An album being sent moves as one: every tile shows the same progress, the row holds Pause and Cancel. Under it,
            // a received album downloads: the row "Downloading" with Pause and Cancel at every width.
            "album-transfer" -> transfers(
                MessageItem(
                    "local:album",
                    "",
                    true,
                    false,
                    UiText.Data("Photos from the offsite."),
                    at(10, 20),
                    delivery = LocalDelivery.SENDING,
                    attachments = (0 until 4).map { index ->
                        AttachmentItem(
                            "local:album",
                            index,
                            if (index == 3) AttachmentKind.VIDEO else AttachmentKind.IMAGE,
                            "IMG_$index.jpg",
                            2_000_000,
                            4f / 3f,
                            AttachmentStatus.SENDING,
                            progress = .56f
                        )
                    }.let { persistentListOf<AttachmentItem>().addAll(it) }
                ),
                MessageItem(
                    "album-in",
                    "Peer",
                    false,
                    false,
                    UiText.Data(""),
                    at(10, 21),
                    attachments = (0 until 3).map { index ->
                        AttachmentItem(
                            "album-in",
                            index,
                            AttachmentKind.IMAGE,
                            "in-$index.jpg",
                            2_000_000,
                            1f,
                            listOf(AttachmentStatus.PAUSED, AttachmentStatus.LOADING, AttachmentStatus.WAITING)[index],
                            progress = .2f + index * .2f
                        )
                    }.let { persistentListOf<AttachmentItem>().addAll(it) }
                )
            )
            // An album send paused as a whole: "Paused · 45%" with Resume and Cancel.
            "album-paused" -> transfers(
                MessageItem(
                    "local:album",
                    "",
                    true,
                    false,
                    UiText.Data("Photos from the offsite."),
                    at(10, 20),
                    delivery = LocalDelivery.QUEUED,
                    attachments = (0 until 4).map { index ->
                        AttachmentItem(
                            "local:album",
                            index,
                            AttachmentKind.IMAGE,
                            "IMG_$index.jpg",
                            2_000_000,
                            4f / 3f,
                            AttachmentStatus.PAUSED,
                            progress = .45f
                        )
                    }.let { persistentListOf<AttachmentItem>().addAll(it) },
                    local = LocalRow.SENT_MAYBE
                )
            )
            // The video viewer when the file cannot be played: the error line, the scrubber and the controls stay.
            "viewer-error" -> ChatState(
                conversationId = "conversation-id",
                title = UiText.Data("Project"),
                loaded = true,
                viewer = AttachmentItem(
                    "v",
                    0,
                    AttachmentKind.VIDEO,
                    "clip.mp4",
                    10,
                    16f / 9f,
                    AttachmentStatus.READY,
                    localPath = "/nonexistent/clip.mp4"
                )
            )
            // Media M3: the conversation gallery (board B29 to be drawn), media tab.
            "gallery" -> ChatState(
                conversationId = "conversation-id",
                title = UiText.Data("Project"),
                loaded = true,
                gallery = GallerySheet(
                    items = (0 until 7).map { index ->
                        AttachmentItem(
                            "m$index",
                            0,
                            if (index == 2) AttachmentKind.VIDEO else AttachmentKind.IMAGE,
                            "item-$index.jpg",
                            900_000L,
                            1f,
                            if (index == 5) AttachmentStatus.EXPIRED else AttachmentStatus.AVAILABLE
                        )
                    }.let { persistentListOf<AttachmentItem>().addAll(it) },
                    loading = false,
                    hasMore = true
                )
            )
            // Beta flow 13: an agent card with an approval, in the timeline.
            "cards" -> ChatState(
                conversationId = "conversation-id",
                title = UiText.Data("Planner"),
                loaded = true,
                rows = persistentListOf(
                    MessageItem("m", "Planner", false, false, UiText.Data("The release notes are ready."), at(10, 20)),
                    CardItem(
                        "card:plan",
                        at(10, 21),
                        "plan",
                        CardState(
                            "plan",
                            CardLifecycle.READY,
                            "Publish the release notes?",
                            renderAllowed = false,
                            tree = null,
                            resumed = false,
                            hostRequest = null,
                            awaitingDecision = false,
                            draftConflict = false
                        )
                    )
                )
            )
            // Boards MOB-B05 (send failed) and MOB-B08 (offline, queued).
            "outbox" -> ChatState(
                conversationId = "conversation-id",
                title = UiText.Data("Project"),
                loaded = true,
                queued = true,
                rows = persistentListOf(
                    MessageItem("one", "Peer", false, false, UiText.Data("Approved message content."), at(10, 21)),
                    MessageItem(
                        "local:a",
                        "",
                        true,
                        false,
                        UiText.Data("I'll send the revisions this afternoon."),
                        at(10, 22),
                        delivery = LocalDelivery.QUEUED
                    ),
                    MessageItem(
                        "local:b",
                        "",
                        true,
                        false,
                        UiText.Data("Seen, more comments later."),
                        at(10, 23),
                        delivery = LocalDelivery.FAILED
                    )
                )
            )
            "bidi" -> ChatState(
                conversationId = "conversation-id",
                groupId = "group-id",
                title = UiText.Data("\u0641\u0631\u064A\u0642 Ramflux"),
                loaded = true,
                rows = persistentListOf(
                    MessageItem(
                        "a",
                        "\u0645\u0631\u064A\u0645",
                        false,
                        false,
                        UiText.Data("\u0647\u0644 \u0631\u0627\u062C\u0639\u062A \u0627\u0644\u0645\u0644\u0641 v2.pdf\u061F"),
                        at(9, 2, 1)
                    ),
                    MessageItem("b", "Ada\u202Egnp.exe", false, false, UiText.Data("Report attached: invoice\u202Efdp.exe"), at(9, 5)),
                    MessageItem(
                        "c",
                        "Self",
                        true,
                        false,
                        UiText.Data("Yes, 2 \u0645\u0644\u0641\u0627\u062A reviewed."),
                        at(9, 7),
                        receipt = Receipt.READ
                    )
                ),
                firstUnreadId = "b",
                peerTyping = true
            )
            else -> ChatState(
                conversationId = "conversation-id",
                groupId = if (kind == "group") "group-id" else null,
                title = UiText.Data("Project"),
                loaded = true,
                rows = persistentListOf(
                    MessageItem(
                        "one",
                        "Peer",
                        false,
                        false,
                        UiText.Data("Approved message content."),
                        at(9, 20, 1),
                        reactions = persistentListOf(ReactionCount("+", 1), ReactionCount(String(Character.toChars(0x1F44D)), 2))
                    ),
                    CallItem("call", at(9, 21, 1)),
                    MessageItem(
                        "two",
                        "Self",
                        true,
                        false,
                        UiText.Data("Own group message"),
                        at(9, 22),
                        replyPreview = UiText.Data("Approved message content."),
                        receipt = Receipt.DELIVERED,
                        edited = true
                    )
                ),
                unavailable = uiText(R.string.ui_sending_unavailable_value, uiText(R.string.ui_the_sdk_operation_is_not_available_in_this))
            )
        }
        val direction = if (android.text.TextUtils.getLayoutDirectionFromLocale(java.util.Locale.forLanguageTag(localeTag)) ==
            android.view.View.LAYOUT_DIRECTION_RTL
        ) {
            LayoutDirection.Rtl
        } else {
            LayoutDirection.Ltr
        }
        // The dialog is its own window, sized by the device: the device takes the capture's size for it.
        val dialog = kind.endsWith("-dialog")
        if (dialog) {
            org.robolectric.RuntimeEnvironment.setQualifiers("w${width}dp-h${HEIGHT}dp-mdpi")
            org.robolectric.RuntimeEnvironment.setFontScale(fontScale)
        }
        val frame = framed(kind)
        // The boards use the 24-hour clock; the screen follows the device setting.
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        android.provider.Settings.System.putString(context.contentResolver, android.provider.Settings.System.TIME_12_24, "24")
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(localeTag))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.LayoutDirection(direction)) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                        DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width.dp, HEIGHT.dp))) {
                            // The platform image decoder is not on the test JVM: the person's own pictures are read here.
                            androidx.compose.runtime.CompositionLocalProvider(
                                org.ramflux.media.LocalMediaImageSource provides ::testImage
                            ) {
                                RamfluxTheme(dark) {
                                    if (frame) {
                                        Column(Modifier.fillMaxSize()) {
                                            KitStatusBar("9:41")
                                            ChatScreen(state, {}, Modifier.weight(1f), clock = clock, showDetails = true, showCall = true)
                                            Box(
                                                Modifier.fillMaxWidth().height(HOME.dp),
                                                contentAlignment = Alignment.Center
                                            ) { KitHomeIndicator() }
                                        }
                                    } else {
                                        ChatScreen(state, {}, clock = clock)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val path = "build/outputs/roborazzi/chat-$width-$dark-$kind-$localeTag-font$fontScale.png"
        if (kind == "viewer-error") {
            // The player reports the undecodable file asynchronously; the capture waits for the error line.
            compose.waitUntil(VIEWER_ERROR_WAIT_MS) { compose.onAllNodesWithTag("viewer-error").fetchSemanticsNodes().isNotEmpty() }
        }
        if (kind in PICTURES) {
            // The own pictures decode off the main thread; the capture waits for them.
            repeat(PICTURE_WAITS) {
                compose.waitForIdle()
                Thread.sleep(PICTURE_WAIT_MS)
            }
            compose.waitForIdle()
        }
        if (dialog) {
            // The dialog has its own window; the capture takes every window of the screen.
            val confirm = when (kind) {
                "remove-dialog" -> "remove-send-confirm"
                "delete-everyone-dialog", "delete-me-dialog" -> "delete-message-confirm"
                else -> "cancel-send-confirm"
            }
            compose.onNodeWithTag(confirm, useUnmergedTree = true).assertExists()
            com.github.takahirom.roborazzi.captureScreenRoboImage(path)
        } else {
            compose.onRoot().captureRoboImage(path)
        }
    }

    private fun framed(kind: String) = kind == "board" || kind == "actions"

    /** A local picture scaled to [target] on its long edge, read with the test JVM's decoder. */
    private fun testImage(file: java.io.File, target: Int): androidx.compose.ui.graphics.ImageBitmap? {
        val full = android.graphics.BitmapFactory.decodeFile(file.path) ?: return null
        val scale = target.toFloat() / maxOf(full.width, full.height)
        val scaled = if (scale < 1f) {
            android.graphics.Bitmap.createScaledBitmap(
                full,
                maxOf(1, (full.width * scale).toInt()),
                maxOf(1, (full.height * scale).toInt()),
                true
            )
        } else {
            full
        }
        return scaled.asImageBitmap()
    }

    /**
     * A real local picture (the person's own staged copy), drawn once per [index] into the test's cache: a warm gradient
     * with a dark band, so a dimmed tile is recognisably a photo.
     */
    private fun picture(index: Int): String {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = java.io.File(context.cacheDir, "fixture-picture-$index.jpg")
        if (file.isFile) return file.path
        val bitmap = android.graphics.Bitmap.createBitmap(PICTURE_W, PICTURE_H, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val hues = listOf(28f, 200f, 120f, 330f)
        val paint = android.graphics.Paint().apply {
            shader = android.graphics.LinearGradient(
                0f, 0f, PICTURE_W.toFloat(), PICTURE_H.toFloat(),
                android.graphics.Color.HSVToColor(floatArrayOf(hues[index % hues.size], .55f, .95f)),
                android.graphics.Color.HSVToColor(floatArrayOf((hues[index % hues.size] + 40f) % 360f, .7f, .55f)),
                android.graphics.Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, PICTURE_W.toFloat(), PICTURE_H.toFloat(), paint)
        paint.shader = null
        paint.color = android.graphics.Color.argb(150, 20, 30, 40)
        canvas.drawRect(0f, PICTURE_H * .62f, PICTURE_W.toFloat(), PICTURE_H * .78f, paint)
        paint.color = android.graphics.Color.argb(230, 255, 245, 200)
        canvas.drawCircle(PICTURE_W * .72f, PICTURE_H * .3f, PICTURE_H * .12f, paint)
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        return file.path
    }

    /** An own picture send cancelled before its request left, with its staged picture. */
    private fun cancelled(id: String, caption: String, sentAt: Long?) = MessageItem(
        id,
        "",
        true,
        false,
        UiText.Data(caption),
        sentAt,
        delivery = LocalDelivery.FAILED,
        attachments = persistentListOf(
            AttachmentItem(
                id,
                0,
                AttachmentKind.IMAGE,
                "IMG_1.jpg",
                2_000_000,
                4f / 3f,
                AttachmentStatus.CANCELLED,
                localPath = picture(id.last().digitToInt())
            )
        ),
        local = LocalRow.CANCELLED
    )

    /** An own media send under a delete for everyone: [count] pictures, deleting or not deleted, each with its own picture. */
    private fun deleting(id: String, count: Int, status: AttachmentStatus, sentAt: Long?, undecided: Boolean = false): MessageItem {
        val failed = status == AttachmentStatus.DELETE_FAILED
        return MessageItem(
            id,
            "",
            true,
            false,
            UiText.Data(""),
            sentAt,
            delivery = if (failed) LocalDelivery.FAILED else LocalDelivery.SENDING,
            attachments = (0 until count).map { index ->
                AttachmentItem(id, index, AttachmentKind.IMAGE, "IMG_$index.jpg", 2_000_000, 4f / 3f, status, localPath = picture(index))
            }.let { persistentListOf<AttachmentItem>().addAll(it) },
            failure = if (failed) uiText(R.string.chat_delete_everyone_failed) else null,
            failureDetail = if (undecided) uiText(R.string.chat_delete_everyone_maybe_reached) else null,
            local = if (failed) LocalRow.UNDECIDED else LocalRow.DELETING
        )
    }

    private fun transfers(vararg rows: MessageItem) = ChatState(
        conversationId = "conversation-id",
        title = UiText.Data("Project"),
        loaded = true,
        rows = persistentListOf<TimelineItem>().addAll(rows.toList())
    )
}

private const val HEIGHT = 852

/** States that draw the person's own pictures; their capture waits for the decode. */
private val PICTURES = setOf("delete-picture", "delete-album", "send-stopped", "cancelled-picture", "remove-dialog")
private const val PICTURE_WAITS = 15
private const val PICTURE_WAIT_MS = 100L
private const val PICTURE_W = 640
private const val PICTURE_H = 480
private const val VIEWER_ERROR_WAIT_MS = 10_000L
private const val HOME = 30
