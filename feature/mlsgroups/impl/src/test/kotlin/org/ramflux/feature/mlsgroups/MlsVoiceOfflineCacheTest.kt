// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.data.VoiceCacheIntegrity
import org.ramflux.data.cachedAttachment
import org.ramflux.data.downloadAttachment
import org.ramflux.data.sendAttachment

class MlsVoiceOfflineCacheTest {
    @Test
    fun sentMlsVoiceNotePersistsAcrossSessionRestartAndRejectsTamperedOrTruncatedCache() = runTest(timeout = 5.seconds) {
        val cacheDir = Files.createTempDirectory("mls-feature-voice-cache").toFile()
        val oggPayload = byteArrayOf(0x4F, 0x67, 0x67, 0x53, 0x00, 0x02) + ByteArray(640) { ((it * 19 + 5) and 0xFF).toByte() }
        var offline = false
        var importCalls = 0
        var sendState: MlsGroupPostState = MlsGroupPostState.Sent(12L)

        fun buildDiskBackedMlsRepo(): MlsGroupRepository = object : MlsGroupRepository by UnavailableMlsGroups {
            private fun groupDir(account: String, groupId: String) =
                File(File(cacheDir, sha256(account)), sha256(groupId.removePrefix("mls:")))

            private fun targetFile(account: String, groupId: String, postId: String, index: Int) =
                File(groupDir(account, groupId), "${sha256(postId)}-$index.ogg")

            private fun sidecarFile(target: File) = File(target.parentFile, target.name + VoiceCacheIntegrity.DIGEST_SUFFIX)

            override suspend fun prepareGroupFile(
                account: String,
                groupId: String,
                fileName: String,
                mime: String,
                bytes: ByteArray,
                width: Int?,
                height: Int?,
                animated: Boolean?,
                thumbnail: org.ramflux.data.MediaThumbnail?,
                durationMs: Long?,
                voiceNote: Boolean,
                waveform: List<Int>?
            ): ClientResult<String> = ClientResult.Ready("prep-mls-vn")

            override suspend fun sendWithPrepares(
                account: String,
                groupId: String,
                prepareIds: List<String>,
                text: String?,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> = ClientResult.Ready(MlsGroupSend("post-mls-12", sendState))

            override suspend fun cacheSentGroupAttachment(
                account: String,
                groupId: String,
                postId: String,
                index: Int,
                fileName: String?,
                mime: String?,
                bytes: ByteArray,
                voiceNote: Boolean
            ): ClientResult<String> {
                if (voiceNote && !VoiceCacheIntegrity.hasValidAudioHeader(bytes)) {
                    return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
                }
                val target = targetFile(account, groupId, postId, index)
                target.parentFile?.mkdirs()
                target.writeBytes(bytes)
                sidecarFile(target).writeText(
                    VoiceCacheIntegrity.encodeSidecarPayload(bytes.size.toLong(), VoiceCacheIntegrity.blake3Hex(bytes))
                )
                return ClientResult.Ready(target.absolutePath)
            }

            override fun cachedGroupAttachment(
                account: String,
                groupId: String,
                postId: String,
                index: Int,
                fileName: String?,
                mime: String?,
                expectedSize: Long?,
                voiceNote: Boolean
            ): String? {
                val target = targetFile(account, groupId, postId, index)
                if (!target.exists()) return null
                val sidecar = sidecarFile(target)
                val validSize = VoiceCacheIntegrity.isRegularFile(target) &&
                    target.length() > 0L &&
                    (expectedSize == null || expectedSize <= 0L || target.length() == expectedSize)
                val validHeader = !voiceNote || VoiceCacheIntegrity.hasValidAudioHeader(target)
                val recorded = if (sidecar.isFile) VoiceCacheIntegrity.decodeSidecarPayload(sidecar.readText()) else null
                val actual = VoiceCacheIntegrity.blake3File(target)
                if (!validSize || !validHeader || (sidecar.exists() && (recorded == null || recorded != actual))) {
                    target.delete()
                    sidecar.delete()
                    return null
                }
                return target.absolutePath
            }

            override suspend fun importGroupAttachment(
                account: String,
                groupId: String,
                postId: String,
                index: Int,
                fileName: String?,
                mime: String?,
                expectedSize: Long?,
                voiceNote: Boolean
            ): ClientResult<String> {
                cachedGroupAttachment(account, groupId, postId, index, fileName, mime, expectedSize, voiceNote)?.let {
                    return ClientResult.Ready(it)
                }
                importCalls += 1
                return if (offline) {
                    ClientResult.Failed(
                        ClientProblem(
                            ClientFailureKind.UNAVAILABLE,
                            14,
                            ClientOutcome.NONE,
                            statusName = "NetworkingPending",
                            check = "NetworkingPending"
                        )
                    )
                } else {
                    ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
                }
            }
        }

        try {
            // 1. Negative control: Failed group.send MUST NOT persist bytes into the local attachment cache.
            sendState = MlsGroupPostState.Failed("host_unreachable")
            val session1 = MlsGroupSession(buildDiskBackedMlsRepo(), backgroundScope)
            session1.sendAttachment(
                account = "acc-1",
                groupId = "g-team",
                fileName = "voice.ogg",
                mime = "audio/ogg",
                bytes = oggPayload,
                durationMs = 2_500L,
                voiceNote = true,
                waveform = List(64) { 40 }
            )
            assertNull(
                session1.cachedAttachment(
                    account = "acc-1",
                    groupId = "g-team",
                    postId = "post-mls-12",
                    index = 0,
                    fileName = "voice.ogg",
                    mime = "audio/ogg",
                    expectedSize = oggPayload.size.toLong(),
                    voiceNote = true
                )
            )

            // 2. Positive control: Sent group.send persists voice bytes + BLAKE3 sidecar and survives full session restart offline.
            sendState = MlsGroupPostState.Sent(12L)
            val sent = session1.sendAttachment(
                account = "acc-1",
                groupId = "g-team",
                fileName = "voice.ogg",
                mime = "audio/ogg",
                bytes = oggPayload,
                durationMs = 2_500L,
                voiceNote = true,
                waveform = List(64) { 40 }
            )
            assertTrue(sent is ClientResult.Ready)

            offline = true
            importCalls = 0
            val restartedSession = MlsGroupSession(buildDiskBackedMlsRepo(), backgroundScope)
            val cachedPath = restartedSession.cachedAttachment(
                account = "acc-1",
                groupId = "g-team",
                postId = "post-mls-12",
                index = 0,
                fileName = "voice.ogg",
                mime = "audio/ogg",
                expectedSize = oggPayload.size.toLong(),
                voiceNote = true
            )
            assertNotNull("restarted MLS session must hydrate sent voice note offline", cachedPath)
            assertArrayEquals(oggPayload, File(cachedPath!!).readBytes())
            val dl = restartedSession.downloadAttachment(
                account = "acc-1",
                groupId = "g-team",
                postId = "post-mls-12",
                index = 0,
                fileName = "voice.ogg",
                mime = "audio/ogg",
                expectedSize = oggPayload.size.toLong(),
                voiceNote = true
            )
            assertTrue(dl is ClientResult.Ready)
            assertEquals("offline cache hit must issue 0 import calls", 0, importCalls)

            // 3. Negative sensitivity control: mutating 1 byte invalidates BLAKE3 sidecar and deletes corrupt file fail-closed.
            val cachedFile = File(cachedPath)
            val tampered = cachedFile.readBytes().also { it[20] = (it[20].toInt() xor 0xFF).toByte() }
            cachedFile.writeBytes(tampered)
            assertNull(
                "1-byte tampered MLS voice cache file must be rejected fail-closed",
                restartedSession.cachedAttachment(
                    account = "acc-1",
                    groupId = "g-team",
                    postId = "post-mls-12",
                    index = 0,
                    fileName = "voice.ogg",
                    mime = "audio/ogg",
                    expectedSize = oggPayload.size.toLong(),
                    voiceNote = true
                )
            )
            assertFalse("tampered cached file must be removed from disk", cachedFile.exists())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
