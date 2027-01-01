// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlinx.collections.immutable.toImmutableList
import org.ramflux.data.MlsAdminRules
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupChangeKind
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupQueuedReason
import org.ramflux.data.MlsGroupWarning
import org.ramflux.data.MlsLine
import org.ramflux.data.MlsLineName
import org.ramflux.data.MlsLines
import org.ramflux.data.MlsLocalPhase
import org.ramflux.data.MlsLocalSend
import org.ramflux.data.MlsSendFailure
import org.ramflux.data.MlsTimelineState
import org.ramflux.data.VoiceTranscriptUiState
import org.ramflux.data.cards.CardImageSource
import org.ramflux.data.cards.CardState
import org.ramflux.designsystem.UiText

/** Maps the session's timeline of one MLS group to the shared chat screen's rows. Pure; nothing here logs. */
internal object MlsGroupChatMapping {
    private const val MILLIS = 1000L
    private const val PREVIEW = 140
    const val POSTED = "l"
    const val LOCAL = "u"

    /** The placeholder row of an `undecryptable` warning, followed by its `from_log_seq`. */
    const val PLACEHOLDER = "x"

    private data class ConfirmedRow(val item: TimelineItem, val logSeq: Long?, val orderMs: Long?)

    /**
     * The rows of the timeline. [voided] are the commits a void row undid (the session's record plus the void rows of the window):
     * their service rows carry the "Undone" mark. [undecryptable] adds one placeholder row at its `from_log_seq`, only once the
     * window covers that position (the older pages load by the M2 paging path). Confirmed rows stay strictly in `log_seq` order;
     * local pending/queued/delayed/failed sends merge chronologically relative to confirmed rows instead of staying pinned at the bottom.
     */
    fun rows(
        timeline: MlsTimelineState,
        voided: Set<Long> = emptySet(),
        undecryptable: MlsGroupWarning.Undecryptable? = null,
        isAdmin: Boolean = false,
        downloads: Map<String, String> = emptyMap(),
        downloading: Set<String> = emptySet(),
        failedDownloads: Map<String, String> = emptyMap(),
        cardStates: Map<String, CardState> = emptyMap(),
        cardStale: Map<String, Pair<String, Long>> = emptyMap(),
        cardImages: CardImageSource = CardImageSource.None,
        transcriptOverrides: Map<String, VoiceTranscriptUiState> = emptyMap(),
        collapsedTranscriptPostIds: Set<String> = emptySet()
    ): List<TimelineItem> {
        val window = timeline.window
        val undone = voided + MlsAdminRules.voidedBy(window)
        val confirmed = ArrayList<ConfirmedRow>(window.posts.size + 2)
        var placeholder = undecryptable?.takeIf { it.count > 0 && it.fromLogSeq != null && coversPosition(window, it.fromLogSeq ?: 0L) }

        // Rows go in log order; the placeholder goes before the first row at or after its position.
        fun push(item: TimelineItem, logSeq: Long?, orderMs: Long? = null) {
            val ph = placeholder
            if (ph != null && logSeq != null && logSeq >= (ph.fromLogSeq ?: Long.MAX_VALUE)) {
                confirmed += ConfirmedRow(placeholderRow(ph), ph.fromLogSeq, null)
                placeholder = null
            }
            confirmed += ConfirmedRow(item, logSeq, orderMs)
        }
        if (window.reachedFloor && !window.hasOlder && window.posts.isNotEmpty()) {
            confirmed += ConfirmedRow(service("floor", GroupLine.Floor, null, undone), null, null)
        }
        val byPost = window.posts.associateBy { it.postId }
        MlsLines.collapse(window.posts).forEach { line ->
            when (line) {
                is MlsLine.Row -> push(
                    row(
                        line.post,
                        timeline,
                        byPost,
                        undone,
                        isAdmin,
                        downloads,
                        downloading,
                        failedDownloads,
                        cardStates,
                        cardStale,
                        cardImages,
                        transcriptOverrides,
                        collapsedTranscriptPostIds
                    ),
                    line.post.logSeq,
                    line.post.appendedAt
                )
                is MlsLine.Group -> push(
                    service(
                        "g" + line.logSeq + ":" + line.kind,
                        if (line.kind == MlsGroupChangeKind.JOINED) {
                            GroupLine.Joined(name(line.names.first()), line.count - 1)
                        } else {
                            GroupLine.Left(name(line.names.first()), line.count - 1)
                        },
                        line.logSeq,
                        undone
                    ),
                    line.logSeq
                )
                is MlsLine.Change -> {
                    val target = GroupName(line.change.display, line.change.isMe)
                    val actor = line.actor?.let { GroupName(it.display, it.isMe) }
                    val id = "c" + line.logSeq + ":" + line.change.anchor
                    push(
                        service(
                            id,
                            when (line.change.change) {
                                MlsGroupChangeKind.REMOVED -> GroupLine.Removed(actor, target)
                                MlsGroupChangeKind.BANNED -> GroupLine.Banned(actor, target)
                                MlsGroupChangeKind.UNBANNED -> GroupLine.Updated
                                else -> GroupLine.Role(actor, target, line.change.role == org.ramflux.data.MlsGroupRole.ADMIN)
                            },
                            line.logSeq,
                            undone
                        ),
                        line.logSeq
                    )
                }
                is MlsLine.Settings -> {
                    val actor = line.actor?.let { GroupName(it.display, it.isMe) }
                    var any = false
                    line.name?.let {
                        any = true
                        push(service("s" + line.logSeq + ":name", GroupLine.Renamed(actor, it), line.logSeq, undone), line.logSeq)
                    }
                    line.approval?.let {
                        any = true
                        push(service("s" + line.logSeq + ":approval", GroupLine.Approval(actor, it), line.logSeq, undone), line.logSeq)
                    }
                    if (!any) push(service("s" + line.logSeq, GroupLine.Updated, line.logSeq, undone), line.logSeq)
                }
            }
        }
        placeholder?.let { confirmed += ConfirmedRow(placeholderRow(it), it.fromLogSeq, null) }
        val filteredLocals = suppressLandedSubmitting(window.posts, timeline.locals)
        if (filteredLocals.isEmpty()) return confirmed.map { it.item }
        return mergeLocals(confirmed, filteredLocals)
    }

    /**
     * Suppresses at most one in-flight `SUBMITTING` local send (`postId == null`) per post-baseline own confirmed
     * post (or SDK-sourced `post:<id>` local) when `group.event(post)` or `group.history` lands before `group.send`
     * returns. `NOT_SENT` failed rows and `postId`-bound rows are never suppressed here.
     */
    private fun suppressLandedSubmitting(posts: List<MlsGroupPost>, locals: List<MlsLocalSend>): List<MlsLocalSend> {
        if (locals.none { it.phase == MlsLocalPhase.SUBMITTING && it.postId == null }) return locals
        val usedWindowPostIds = locals.mapNotNullTo(HashSet()) { it.postId }
        val usedSdkLocalPostIds = HashSet<String>()
        val kept = ArrayList<MlsLocalSend>(locals.size)
        for (send in locals) {
            if (send.phase != MlsLocalPhase.SUBMITTING || send.postId != null) {
                kept += send
                continue
            }
            val matchedWindow = posts.firstOrNull { post ->
                post.author?.isMe == true &&
                    post.postId.isNotEmpty() &&
                    post.state != MlsGroupPostState.Deleted &&
                    post.kind == MlsGroupPostKind.TEXT &&
                    post.postId !in usedWindowPostIds &&
                    post.postId !in send.baselinePostIds &&
                    (send.anchorLogSeq == null || (post.logSeq ?: Long.MAX_VALUE) > send.anchorLogSeq!!) &&
                    post.text == send.text &&
                    post.replyTo == send.replyTo
            }
            if (matchedWindow != null) {
                usedWindowPostIds.add(matchedWindow.postId)
                continue
            }
            val matchedSdkLocal = locals.firstOrNull { other ->
                other.localId != send.localId &&
                    other.postId != null &&
                    other.postId !in usedSdkLocalPostIds &&
                    other.postId !in send.baselinePostIds &&
                    other.text == send.text &&
                    other.replyTo == send.replyTo
            }
            val sdkPostId = matchedSdkLocal?.postId
            if (sdkPostId != null) {
                usedSdkLocalPostIds.add(sdkPostId)
                continue
            }
            kept += send
        }
        return kept
    }

    private fun mergeLocals(confirmed: List<ConfirmedRow>, locals: List<MlsLocalSend>): List<TimelineItem> {
        val sorted = locals.sortedWith(compareBy<MlsLocalSend>({ if (it.createdAt > 0L) 0 else 1 }, { it.createdAt }))
        val buckets = HashMap<Int, ArrayList<TimelineItem>>()
        for (send in sorted) {
            val slot = if (send.createdAt <= 0L) {
                confirmed.size
            } else {
                val anchor = send.anchorLogSeq
                val minSlot = if (anchor != null) {
                    val idx = confirmed.indexOfLast { it.logSeq != null && it.logSeq <= anchor }
                    if (idx >= 0) idx + 1 else 0
                } else {
                    0
                }
                var target = confirmed.size
                for (i in minSlot until confirmed.size) {
                    val rowMs = confirmed[i].orderMs
                    if (rowMs != null && rowMs > send.createdAt) {
                        target = i
                        break
                    }
                }
                target
            }
            buckets.getOrPut(slot) { ArrayList() }.add(local(send))
        }
        val out = ArrayList<TimelineItem>(confirmed.size + sorted.size)
        for (i in confirmed.indices) {
            buckets[i]?.let { out.addAll(it) }
            out.add(confirmed[i].item)
        }
        buckets[confirmed.size]?.let { out.addAll(it) }
        return out
    }

    /** True when the loaded window reaches [logSeq]: it starts at or before it, or nothing older exists. */
    private fun coversPosition(window: org.ramflux.data.MlsTimelineWindow, logSeq: Long): Boolean {
        val oldest = window.oldest ?: return false
        if (window.trimmedNewest || window.gapAfter != null) return oldest <= logSeq && logSeq <= window.newest
        return oldest <= logSeq || !window.hasOlder
    }

    private fun placeholderRow(warning: MlsGroupWarning.Undecryptable): MessageItem {
        val from = warning.fromLogSeq ?: 0L
        val count = warning.count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        return service(PLACEHOLDER + from, GroupLine.Undecryptable(count), from, emptySet())
    }

    /** The id of the first service row at [logSeq] (the head commit's row), or null when it is not drawn. */
    fun rowIdAt(rows: List<TimelineItem>, logSeq: Long): String? = rows.firstOrNull {
        it is MessageItem && it.service && it.line !is GroupLine.VoidBy && it.line !is GroupLine.Void &&
            it.line !is GroupLine.Undecryptable && slotOf(it.id) == logSeq
    }?.id

    /** The group log position a service row id names (`c250:anchor`, `s250:name`, `g250:JOINED`, `l251`), or null. */
    fun slotOf(rowId: String): Long? = rowId.drop(1).takeWhile { it.isDigit() }.toLongOrNull()

    private fun name(value: MlsLineName) = GroupName(value.display, value.isMe)

    private fun service(id: String, line: GroupLine, logSeq: Long?, voided: Set<Long>) = MessageItem(
        id = id, sender = "", own = false, deleted = false, content = UiText.Empty, sentAt = null, service = true, line = line,
        undone = logSeq != null && logSeq in voided
    )

    private fun row(
        post: MlsGroupPost,
        timeline: MlsTimelineState,
        byPost: Map<String, MlsGroupPost>,
        voided: Set<Long>,
        isAdmin: Boolean,
        downloads: Map<String, String>,
        downloading: Set<String>,
        failedDownloads: Map<String, String>,
        cardStates: Map<String, CardState>,
        cardStale: Map<String, Pair<String, Long>>,
        cardImages: CardImageSource,
        transcriptOverrides: Map<String, VoiceTranscriptUiState>,
        collapsedTranscriptPostIds: Set<String>
    ): MessageItem {
        val id = POSTED + post.logSeq
        when (post.kind) {
            MlsGroupPostKind.VOID -> return service(
                id,
                post.by?.let { GroupLine.VoidBy(GroupName(it.display, it.isMe)) } ?: GroupLine.Void,
                post.logSeq,
                voided
            )
            MlsGroupPostKind.CARD -> if (post.state != MlsGroupPostState.Deleted) {
                val surfaceRef = post.surfaceRef?.takeIf { it.isNotBlank() }
                    ?: return service(id, GroupLine.Unsupported, post.logSeq, voided)
                val cardState = cardStates[surfaceRef]
                    ?: return service(id, GroupLine.Unsupported, post.logSeq, voided)
                val author = post.author
                val own = author?.isMe == true
                val deleting = post.postId in timeline.deleting
                val stale = cardStale[surfaceRef]
                val sentAt = post.appendedAt?.let { it / MILLIS }?.takeIf { it > 0L }
                val card = CardItem(
                    id = "card:" + surfaceRef,
                    sentAt = sentAt,
                    ref = surfaceRef,
                    state = cardState,
                    staleKey = stale?.first,
                    staleSeq = stale?.second ?: 0L,
                    images = cardImages
                )
                return MessageItem(
                    id = id,
                    sender = if (own) "" else author?.display.orEmpty(),
                    own = own,
                    deleted = false,
                    content = UiText.Empty,
                    sentAt = sentAt,
                    replyPreview = replyPreviewOf(post, byPost, cardStates),
                    reactions = post.reactions
                        .filter { it.count > 0L }
                        .map { ReactionCount(it.token, it.count.toInt(), it.mine, it.by.toImmutableList()) }
                        .toImmutableList(),
                    senderAi = author?.aiFlag == true,
                    groupDelivery = if (deleting) GroupDelivery(GroupDeliveryKind.DELETING, GroupReason.DELETING) else null,
                    deletable = (own || isAdmin) && !deleting && post.logSeq != null,
                    card = card
                )
            }
            MlsGroupPostKind.UNKNOWN, MlsGroupPostKind.MEMBERSHIP, MlsGroupPostKind.SETTINGS, MlsGroupPostKind.DISSOLVED -> return service(
                id,
                GroupLine.Updated,
                post.logSeq,
                voided
            )
            MlsGroupPostKind.TEXT, MlsGroupPostKind.ATTACHMENT -> Unit
        }
        val author: MlsGroupAuthor? = post.author
        val deleted = post.state == MlsGroupPostState.Deleted
        val own = author?.isMe == true
        val deleting = post.postId in timeline.deleting
        val attachments = if (deleted) {
            emptyList()
        } else {
            post.attachments.mapIndexed { index, att ->
                val key = "$id/$index"
                val localPath = downloads[key]
                val kind = when (org.ramflux.data.MediaAttachment.kindOf(att.mime, att.name)) {
                    org.ramflux.data.MediaKind.IMAGE -> AttachmentKind.IMAGE
                    org.ramflux.data.MediaKind.ANIMATED -> AttachmentKind.ANIMATED
                    org.ramflux.data.MediaKind.VIDEO -> AttachmentKind.VIDEO
                    org.ramflux.data.MediaKind.FILE -> if (att.mime.lowercase().startsWith("image/")) {
                        AttachmentKind.IMAGE
                    } else {
                        AttachmentKind.FILE
                    }
                }
                val failureCode = failedDownloads[key]
                val status = when {
                    localPath != null -> AttachmentStatus.READY
                    att.expired || isExpiredVoiceErrorCode(failureCode) -> AttachmentStatus.EXPIRED
                    key in downloading -> AttachmentStatus.LOADING
                    failureCode != null -> AttachmentStatus.FAILED
                    else -> AttachmentStatus.AVAILABLE
                }
                val note = if (status == AttachmentStatus.FAILED && att.voiceNote && isOfflineVoiceErrorCode(failureCode)) {
                    UiText.Resource(org.ramflux.feature.chat.impl.R.string.chat_voice_offline_uncached)
                } else {
                    null
                }
                val width = att.width
                val height = att.height
                val aspect = if (width != null && height != null && width > 0 && height > 0) {
                    (width.toFloat() / height).coerceIn(
                        org.ramflux.data.MediaAttachment.MIN_RATIO,
                        org.ramflux.data.MediaAttachment.MAX_RATIO
                    )
                } else {
                    1f
                }
                AttachmentItem(
                    messageId = id,
                    index = index,
                    kind = if (att.voiceNote) AttachmentKind.FILE else kind,
                    fileName = att.name.ifBlank { "attachment" },
                    size = att.size,
                    aspect = aspect,
                    status = status,
                    localPath = localPath,
                    mime = att.mime,
                    durationMs = att.durationMs,
                    note = note,
                    width = width,
                    height = height,
                    animatedFlag = att.animated,
                    voiceNote = att.voiceNote,
                    voicePlayed = att.voicePlayed,
                    waveform = att.waveform.orEmpty().toImmutableList()
                )
            }
        }
        val hydratedTranscript = if (deleted) {
            null
        } else {
            post.voiceTranscript ?: post.attachments.firstNotNullOfOrNull { if (it.voiceNote) it.voiceTranscript else null }
        }
        val transcriptState = if (deleted || post.postId.isEmpty() || attachments.none { it.voiceNote }) {
            VoiceTranscriptUiState.Idle
        } else {
            val localOverride = transcriptOverrides[post.postId]
            val sessionState = timeline.transcriptStates[post.postId]
            val hydratedUi = hydratedTranscript?.toUiState()
            when {
                localOverride is VoiceTranscriptUiState.Loading &&
                    localOverride.phase == null &&
                    sessionState is VoiceTranscriptUiState.Loading &&
                    sessionState.phase != null -> sessionState
                localOverride != null -> localOverride
                sessionState != null -> sessionState
                hydratedUi != null -> hydratedUi
                else -> VoiceTranscriptUiState.Idle
            }
        }
        return MessageItem(
            id = id,
            sender = if (own) "" else author?.display.orEmpty(),
            own = own,
            deleted = deleted,
            content = when {
                deleted -> UiText.Resource(
                    org.ramflux.feature.chat.impl.R.string.group_timeline_deleted
                )
                post.kind == MlsGroupPostKind.ATTACHMENT && attachments.isEmpty() && post.text.isNullOrBlank() ->
                    UiText.Resource(
                        org.ramflux.feature.chat.impl.R.string.chat_media_loading
                    )
                else -> UiText.Data(post.text.orEmpty())
            },
            sentAt = post.appendedAt?.let { it / MILLIS }?.takeIf { it > 0L },
            revision = post.revision,
            edited = !deleted && (post.editedAt != null || post.revision > 1L),
            replyPreview = replyPreviewOf(post, byPost, cardStates),
            reactions = post.reactions
                .filter { it.count > 0L }
                .map { ReactionCount(it.token, it.count.toInt(), it.mine, it.by.toImmutableList()) }
                .toImmutableList(),
            attachments = attachments.toImmutableList(),
            senderAi = author?.aiFlag == true,
            groupDelivery = if (deleting) GroupDelivery(GroupDeliveryKind.DELETING, GroupReason.DELETING) else null,
            deletable = (own || isAdmin) && !deleted && !deleting && post.logSeq != null,
            voiceTranscript = transcriptState,
            voiceTranscriptCollapsed = !deleted && post.postId in collapsedTranscriptPostIds
        )
    }

    private fun replyPreviewOf(post: MlsGroupPost, byPost: Map<String, MlsGroupPost>, cardStates: Map<String, CardState>): UiText? {
        val replied = post.replyTo?.let { byPost[it] } ?: return null
        if (replied.state == MlsGroupPostState.Deleted) return null
        val excerpt = replied.text?.takeIf { it.isNotBlank() }
            ?: replied.takeIf { it.kind == MlsGroupPostKind.CARD }
                ?.surfaceRef
                ?.let { cardStates[it]?.fallback }
                ?.takeIf { it.isNotBlank() }
        if (excerpt != null) {
            return UiText.Untrusted(excerpt.take(PREVIEW), org.ramflux.designsystem.UntrustedKind.Excerpt)
        }
        if (replied.attachments.any { it.voiceNote }) {
            return UiText.Resource(org.ramflux.feature.chat.impl.R.string.chat_voice_message)
        }
        return null
    }

    private fun local(send: MlsLocalSend): MessageItem {
        val delivery: LocalDelivery?
        val state: GroupDelivery?
        when (send.phase) {
            MlsLocalPhase.SUBMITTING -> {
                delivery = LocalDelivery.SENDING
                state = null
            }
            MlsLocalPhase.QUEUED -> {
                delivery = null
                state = GroupDelivery(
                    GroupDeliveryKind.QUEUED,
                    when (send.queuedReason) {
                        MlsGroupQueuedReason.CATCHING_UP -> GroupReason.CATCHING_UP
                        MlsGroupQueuedReason.HOST_UNREACHABLE -> GroupReason.HOST_UNREACHABLE
                        MlsGroupQueuedReason.FETCHING_TOKENS -> GroupReason.FETCHING_TOKENS
                        else -> GroupReason.WAITING
                    }
                )
            }
            MlsLocalPhase.DELAYED -> {
                delivery = null
                state = GroupDelivery(GroupDeliveryKind.DELAYED, GroupReason.DELAYED, send.sendAfter)
            }
            MlsLocalPhase.NOT_SENT -> {
                delivery = LocalDelivery.FAILED
                state = notSent(send.failure)
            }
        }
        return MessageItem(
            id = LOCAL + send.localId,
            sender = "",
            own = true,
            deleted = false,
            content = UiText.Data(send.text),
            sentAt = (send.createdAt / MILLIS).takeIf { it > 0L },
            delivery = delivery,
            groupDelivery = state
        )
    }

    /** The typed reason of a refused or failed send; an unknown code is the generic text, never the code. */
    fun notSent(failure: MlsSendFailure?): GroupDelivery = when {
        failure == null -> GroupDelivery(GroupDeliveryKind.NOT_SENT, GroupReason.GENERIC)
        failure.unavailable -> GroupDelivery(GroupDeliveryKind.NOT_SENT, GroupReason.UNAVAILABLE)
        failure.rateLimited -> {
            val resetsAt = failure.quota?.resetsAt
            if (resetsAt != null) {
                GroupDelivery(GroupDeliveryKind.NOT_SENT, GroupReason.RATE_LIMITED, resetsAt)
            } else {
                GroupDelivery(GroupDeliveryKind.NOT_SENT, GroupReason.RATE_LIMITED_NO_RESET)
            }
        }
        else -> GroupDelivery(GroupDeliveryKind.NOT_SENT, reasonOf(failure.code), failure.detail)
    }

    fun reasonOf(code: String?): GroupReason = when (code) {
        "too_large" -> GroupReason.TOO_LARGE
        "not_member" -> GroupReason.NOT_MEMBER
        "rejoin_needed" -> GroupReason.REJOIN_NEEDED
        "host_unreachable" -> GroupReason.HOST_UNREACHABLE
        "paced" -> GroupReason.PACED
        "rate_limited" -> GroupReason.RATE_LIMITED_NO_RESET
        "message_not_found" -> GroupReason.MESSAGE_NOT_FOUND
        "not_author" -> GroupReason.NOT_AUTHOR
        "not_admin", "not_owner" -> GroupReason.NOT_ADMIN
        "void_not_head" -> GroupReason.VOID_NOT_HEAD
        "not_ready", "policy_not_ready", "catch_up_running" -> GroupReason.SYNCING
        MlsFailure.ACCOUNT_COMMAND_BACKPRESSURE -> GroupReason.SYNC_BUSY
        "mutation_refused", "reaction_capacity", "edit_conflict" -> GroupReason.MUTATION_REFUSED
        else -> GroupReason.GENERIC
    }
}
