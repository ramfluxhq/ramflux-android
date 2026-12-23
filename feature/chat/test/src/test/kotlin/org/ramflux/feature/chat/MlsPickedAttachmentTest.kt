// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.ClientResult
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MediaThumbnail
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.UnavailableMlsGroups
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MlsPickedAttachmentTest {
    class QuirkyMediaProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? = when (uri.lastPathSegment) {
            "blank-mime" -> MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                addRow(arrayOf<Any>("camera_shot", payloadFor(uri).size.toLong()))
            }
            "typed-only" -> null
            "empty" -> MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                addRow(arrayOf<Any>("empty.jpg", 0L))
            }
            "generic-mp4" -> MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                addRow(arrayOf<Any>("clip_no_ext", payloadFor(uri).size.toLong()))
            }
            else -> null
        }

        override fun getType(uri: Uri): String? = when (uri.lastPathSegment) {
            "blank-mime" -> "   "
            "typed-only" -> null
            "empty" -> "image/jpeg"
            "generic-mp4" -> "application/octet-stream"
            else -> null
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (uri.lastPathSegment == "typed-only") throw FileNotFoundException("openFile unsupported")
            return writeTempDescriptor(uri, payloadFor(uri))
        }

        override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor? {
            if (uri.lastPathSegment == "typed-only") {
                val pfd = writeTempDescriptor(uri, payloadFor(uri))
                return AssetFileDescriptor(pfd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
            }
            return super.openTypedAssetFile(uri, mimeTypeFilter, opts)
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        private fun writeTempDescriptor(uri: Uri, bytes: ByteArray): ParcelFileDescriptor {
            val file = File.createTempFile("picked-${uri.lastPathSegment}", ".bin", context!!.cacheDir)
            file.writeBytes(bytes)
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        companion object {
            const val AUTHORITY = "org.ramflux.test.quirkymedia"
            val JPEG_BYTES = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
            val PNG_BYTES = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00
            )
            val MP4_BYTES = byteArrayOf(
                0x00, 0x00, 0x00, 0x14, 0x66, 0x74, 0x79, 0x70,
                0x69, 0x73, 0x6F, 0x6D, 0x00, 0x00, 0x02, 0x00,
                0x69, 0x73, 0x6F, 0x6D, 0x00, 0x00, 0x00, 0x08,
                0x6D, 0x6F, 0x6F, 0x76
            )

            private fun payloadFor(uri: Uri): ByteArray = when (uri.lastPathSegment) {
                "blank-mime" -> JPEG_BYTES
                "typed-only" -> PNG_BYTES
                "generic-mp4" -> MP4_BYTES
                "empty" -> ByteArray(0)
                else -> ByteArray(0)
            }
        }
    }

    @Test
    fun readPickedUriHandlesBlankMimeMagicSniffingTypedDescriptorFallbackAndEmptyGuard() {
        Robolectric.buildContentProvider(QuirkyMediaProvider::class.java).create(QuirkyMediaProvider.AUTHORITY)
        val context = RuntimeEnvironment.getApplication()

        // Blank MIME from OEM picker provider falls back to magic-byte sniffing instead of passing blank MIME.
        val blankMime = readPickedUri(context, Uri.parse("content://${QuirkyMediaProvider.AUTHORITY}/blank-mime"))
        assertTrue(blankMime is PickedRead.Ok)
        blankMime as PickedRead.Ok
        assertEquals("camera_shot", blankMime.name)
        assertEquals("image/jpeg", blankMime.mime)
        assertArrayEquals(QuirkyMediaProvider.JPEG_BYTES, blankMime.bytes)

        // Provider that rejects openFile but supports openTypedAssetFile still reads bytes and resolves PNG magic MIME.
        val typedOnly = readPickedUri(context, Uri.parse("content://${QuirkyMediaProvider.AUTHORITY}/typed-only"))
        assertTrue(typedOnly is PickedRead.Ok)
        typedOnly as PickedRead.Ok
        assertEquals("typed-only", typedOnly.name)
        assertEquals("image/png", typedOnly.mime)
        assertArrayEquals(QuirkyMediaProvider.PNG_BYTES, typedOnly.bytes)

        // Provider returning application/octet-stream for an extensionless MP4 sniffs video/mp4 from container bytes.
        val genericMp4 = readPickedUri(context, Uri.parse("content://${QuirkyMediaProvider.AUTHORITY}/generic-mp4"))
        assertTrue(genericMp4 is PickedRead.Ok)
        genericMp4 as PickedRead.Ok
        assertEquals("clip_no_ext", genericMp4.name)
        assertEquals("video/mp4", genericMp4.mime)
        assertArrayEquals(QuirkyMediaProvider.MP4_BYTES, genericMp4.bytes)

        // Negative control: zero-byte files fail cleanly rather than passing empty bytes to Core.
        val empty = readPickedUri(context, Uri.parse("content://${QuirkyMediaProvider.AUTHORITY}/empty"))
        assertEquals(PickedRead.Failed, empty)
    }

    @Test
    fun sendPickedAttachmentWorksWithoutActiveStateSubscriberAndStillBlocksDissolvedGroups() {
        val nowMs = 1_797_940_620_000L
        var dissolved = false
        val prepared = mutableListOf<Pair<String, String>>()
        val sentPrepares = mutableListOf<List<String>>()
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                MlsGroup(
                    groupId = groupId,
                    name = "Group",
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
                    lastActivityAt = nowMs,
                    unread = 0L,
                    unreadMentions = 0L,
                    readLogSeq = 1L,
                    lastPost = null,
                    dissolved = dissolved
                )
            )

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> = ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 1L, false))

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
                prepared += fileName to mime
                return ClientResult.Ready("prep-${prepared.size}")
            }

            override suspend fun sendWithPrepares(
                account: String,
                groupId: String,
                prepareIds: List<String>,
                text: String?,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> {
                sentPrepares += prepareIds
                return ClientResult.Ready(MlsGroupSend("post-att", MlsGroupPostState.Sent(2L)))
            }

            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)
        }

        Dispatchers.setMain(UnconfinedTestDispatcher())
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val session = MlsGroupSession(repo, sessionScope, clock = { nowMs })
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs })
            // Deliberately do NOT collect vm.state (mirrors picker returning before WhileSubscribed re-emits).
            assertEquals(false, vm.state.value.canSend)
            vm.onAction(ChatAction.Load("acct-1", "g-1", "g-1", "Group"))
            vm.sendPickedAttachment("photo.jpg", "image/jpeg", QuirkyMediaProvider.JPEG_BYTES)
            assertEquals(listOf("photo.jpg" to "image/jpeg"), prepared)
            assertEquals(listOf(listOf("prep-1")), sentPrepares)

            // Negative control: dissolved (read-only) group still refuses attachment sends.
            dissolved = true
            session.loadInfo("acct-1", "g-1")
            vm.sendPickedAttachment("blocked.jpg", "image/jpeg", QuirkyMediaProvider.JPEG_BYTES)
            assertEquals(1, prepared.size)
            assertEquals(1, sentPrepares.size)
        } finally {
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
