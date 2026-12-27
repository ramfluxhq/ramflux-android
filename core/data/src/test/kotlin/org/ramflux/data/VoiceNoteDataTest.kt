// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.FakeAbi

class VoiceNoteDataTest {
    private val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmDraftCipher { key }
    private val digest = {
        object : PlaintextDigest {
            override fun update(bytes: ByteArray, offset: Int, length: Int) = Unit
            override fun hex() = "a".repeat(64)
        }
    }

    @Test fun waveformNormalizationProduces64ClampedBarsAndRespondsToPerturbation() {
        // Silence negative control: all-zero input stays 0 across all 64 bars without NaN or synthetic floor.
        val silence = VoiceNoteSpec.normalizeAmplitudes(List(120) { 0 })
        assertEquals(64, silence.size)
        assertTrue(silence.all { it == 0 })

        // Dynamic speech envelope downsampled from 200 raw samples into 64 bars.
        val speechSamples = (0 until 200).map { idx ->
            when {
                idx in 40..80 -> 18_000
                idx in 120..160 -> 9_000
                else -> 600
            }
        }
        val normalized = VoiceNoteSpec.normalizeAmplitudes(speechSamples)
        assertEquals(64, normalized.size)
        assertTrue(normalized.all { it in 0..100 })
        assertEquals(100, normalized.max())
        assertTrue("quiet segments stay substantially lower than peak speech", normalized.first() < 15)

        // Sensitivity negative control: zeroing the first speech burst must change the normalized 64-bar vector.
        val perturbed = speechSamples.mapIndexed { idx, v -> if (idx in 40..80) 0 else v }
        val perturbedBars = VoiceNoteSpec.normalizeAmplitudes(perturbed)
        assertNotEquals("mutating raw speech amplitudes must alter exported 64-bar waveform", normalized, perturbedBars)

        // Wire sanitizer clamps out-of-bounds values and provides a bounded 64-bar baseline when absent.
        assertEquals(64, VoiceNoteSpec.sanitizeWireWaveform(emptyList()).size)
        assertEquals(listOf(0, 45, 100), VoiceNoteSpec.sanitizeWireWaveform(listOf(-12, 45, 240), targetBars = 3))
    }

    @Test fun durationFormattingCeilsSubSecondClipsToOneSecond() {
        assertEquals("0:01", VoiceNoteSpec.formatDurationText(1L))
        assertEquals("0:01", VoiceNoteSpec.formatDurationText(450L))
        assertEquals("0:01", VoiceNoteSpec.formatDurationText(999L))
        assertEquals("0:12", VoiceNoteSpec.formatDurationText(12_400L))
        assertEquals("1:05", VoiceNoteSpec.formatDurationText(65_000L))
        assertEquals("1:01:01", VoiceNoteSpec.formatDurationText(3_661_000L))
        assertEquals("0:01", VoiceNoteSpec.resolvePreviewDuration(320L, null))
        assertEquals("0:12", VoiceNoteSpec.resolvePreviewDuration(null, "0:12"))
    }

    @Test fun dmVoiceNotePrepareFinishEmitsVoiceFieldsWhileRegularAttachmentNeverEmitsVoiceNoteFalse() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("vn-dm-media").toFile()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.enable" -> json("""{"enabled":true,"source":"node","authority_generation":1}""")
                    "attachment.limits" -> json("""{"max_devices":64,"encoded_ceiling":60000}""")
                    "attachment.prepare.begin" -> json(
                        """{"prepare_id":"p1","generation":1,"max_chunk":524288,"state":"accepting","accepted_through":0}"""
                    )
                    "attachment.prepare.chunk", "attachment.prepare.finish" -> json("""{"prepare_id":"p1","state":"accepted"}""")
                    "conversation.send" -> json("""{"message_id":"m1","conversation_id":"c","delivery_state":"submitted"}""")
                    else -> json("{}")
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/vn-dm", "a".repeat(64)) as org.ramflux.sdk.CoreResult.Success).value
        try {
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {})
            repo.gate.open("a")
            val bars = List(64) { (it * 100) / 63 }

            // Positive control: outbound DM voice note sets voice_note=true, duration_ms, waveform, and omits visual fields.
            val voiceFile = File(repo.outbox("a"), "voice-1.m4a").apply { writeBytes(ByteArray(4_096) { 3 }) }
            val voiceStaged = StagedMedia(
                file = voiceFile,
                fileName = "voice-1.m4a",
                mime = "audio/mp4",
                width = 320,
                height = 240,
                durationMs = 12_400L,
                animated = false,
                thumbnail = MediaThumbnail("image/webp", 64, 64, ByteArray(16) { 1 }),
                voiceNote = true,
                waveform = bars
            )
            val sentVoice = repo.send("a", MediaDestination("c", null), "", listOf(voiceStaged), "op-voice")
            assertTrue(sentVoice is ClientResult.Ready)

            val finishCalls = abi.submitted.filter { it["method"]?.jsonPrimitive?.content == "attachment.prepare.finish" }
            assertEquals(1, finishCalls.size)
            val voiceFinish = finishCalls[0]["body"]!!.jsonObject
            assertEquals(true, voiceFinish["voice_note"]?.jsonPrimitive?.boolean)
            assertEquals(12_400L, voiceFinish["duration_ms"]?.jsonPrimitive?.long)
            assertEquals(bars, voiceFinish["waveform"]!!.jsonArray.map { it.jsonPrimitive.int })
            assertNull("voice_note prepare.finish must omit width", voiceFinish["width"])
            assertNull("voice_note prepare.finish must omit height", voiceFinish["height"])
            assertNull("voice_note prepare.finish must omit animated", voiceFinish["animated"])
            assertNull("voice_note prepare.finish must omit thumbnail", voiceFinish["thumbnail"])

            // Negative control: regular non-voice file send MUST NOT emit `"voice_note": false` (key must be absent).
            val docFile = File(repo.outbox("a"), "report.pdf").apply { writeBytes(ByteArray(2_048) { 9 }) }
            val docStaged = StagedMedia(file = docFile, fileName = "report.pdf", mime = "application/pdf")
            val sentDoc = repo.send("a", MediaDestination("c", null), "", listOf(docStaged), "op-doc")
            assertTrue(sentDoc is ClientResult.Ready)

            val secondFinish = abi.submitted
                .filter { it["method"]?.jsonPrimitive?.content == "attachment.prepare.finish" }[1]["body"]!!.jsonObject
            assertFalse(
                "regular attachment must never include voice_note key on wire",
                secondFinish.containsKey("voice_note")
            )
            assertFalse(secondFinish.containsKey("waveform"))
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun mlsVoiceNotePrepareFinishEmitsCanonicalFieldsAndOmitsVoiceKeyOnRegularAttachment() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("vn-mls-media").toFile()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.enable" -> json("""{"enabled":true,"source":"node","authority_generation":1}""")
                    "attachment.prepare.begin" -> json(
                        """{"prepare_id":"gp1","generation":1,"max_chunk":524288,"state":"accepting","accepted_through":0}"""
                    )
                    "attachment.prepare.chunk", "attachment.prepare.finish" -> json("""{"prepare_id":"gp1","state":"accepted"}""")
                    "group.send" -> json("""{"post_id":"post-1","state":"sent","params":{"log_seq":11}}""")
                    else -> json("{}")
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/vn-mls", "a".repeat(64)) as org.ramflux.sdk.CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client }, downloadRoot = root)
            val mlsSession = MlsGroupSession(repo, backgroundScope)
            val bars = List(64) { (63 - it) }

            val resVoice = mlsSession.sendAttachment(
                account = "a",
                groupId = "g1",
                fileName = "voice-11.m4a",
                mime = "audio/mp4",
                bytes = ByteArray(3_200) { 5 },
                caption = null,
                replyTo = "parent-post-4",
                durationMs = 7_800L,
                voiceNote = true,
                waveform = bars
            )
            assertTrue(resVoice is ClientResult.Ready)

            val mlsVoiceFinish = abi.submitted
                .first { it["method"]?.jsonPrimitive?.content == "attachment.prepare.finish" }["body"]!!.jsonObject
            assertEquals(true, mlsVoiceFinish["voice_note"]?.jsonPrimitive?.boolean)
            assertEquals(7_800L, mlsVoiceFinish["duration_ms"]?.jsonPrimitive?.long)
            assertEquals(bars, mlsVoiceFinish["waveform"]!!.jsonArray.map { it.jsonPrimitive.int })
            assertNull(mlsVoiceFinish["width"])
            assertNull(mlsVoiceFinish["height"])
            assertNull(mlsVoiceFinish["animated"])
            assertNull(mlsVoiceFinish["thumbnail"])

            val groupSendBody = abi.submitted.first { it["method"]?.jsonPrimitive?.content == "group.send" }["body"]!!.jsonObject
            assertEquals("parent-post-4", groupSendBody["reply_to"]?.jsonPrimitive?.content)

            // Negative control: regular MLS attachment omits voice_note and waveform completely.
            val resRegular = mlsSession.sendAttachment(
                account = "a",
                groupId = "g1",
                fileName = "archive.zip",
                mime = "application/zip",
                bytes = ByteArray(1_024) { 2 },
                caption = "Archive"
            )
            assertTrue(resRegular is ClientResult.Ready)
            val mlsRegularFinish = abi.submitted
                .filter { it["method"]?.jsonPrimitive?.content == "attachment.prepare.finish" }[1]["body"]!!.jsonObject
            assertFalse(mlsRegularFinish.containsKey("voice_note"))
            assertFalse(mlsRegularFinish.containsKey("waveform"))
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun localVoicePlayedStorePersistsMonotonicallyReloadsFreshInstanceAndPurgesOnSignOut() = runTest(timeout = 5.seconds) {
        val dir = Files.createTempDirectory("vn-played-store").toFile()
        try {
            val store1 = LocalVoicePlayedStore(dir)
            assertFalse(store1.isPlayed("acc-1", "dm:c1", "msg-42"))
            assertTrue("first markPlayed returns true", store1.markPlayed("acc-1", "dm:c1", "msg-42"))
            assertFalse("idempotent second markPlayed returns false", store1.markPlayed("acc-1", "dm:c1", "msg-42"))
            assertTrue(store1.isPlayed("acc-1", "dm:c1", "msg-42"))
            assertFalse("scope boundary must isolate played state", store1.isPlayed("acc-1", "dm:c2", "msg-42"))
            assertFalse("account boundary must isolate played state", store1.isPlayed("acc-2", "dm:c1", "msg-42"))

            // Independent fresh instance reload verification:
            val store2 = LocalVoicePlayedStore(dir)
            assertTrue("fresh store reload must preserve played flag", store2.isPlayed("acc-1", "dm:c1", "msg-42"))
            assertNotNull(
                "disk representation must never leak raw message id in plaintext",
                dir.listFiles()?.firstOrNull()?.readText()?.also { disk ->
                    assertFalse(disk.contains("msg-42"))
                    assertFalse(disk.contains("c1"))
                }
            )

            store2.purgeAccount("acc-1")
            val store3 = LocalVoicePlayedStore(dir)
            assertFalse("purged account must clear persisted played markers", store3.isPlayed("acc-1", "dm:c1", "msg-42"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun unstartedFirstMessageDmVoiceNoteAddressesCanonicalDmIdAndMapsRefusalsCleanly() = runTest(timeout = 5.seconds) {
        val aliceRoot = DirectConversationsTest.A
        val bobRoot = DirectConversationsTest.B
        val canonicalDmId = requireNotNull(DirectConversationId.derive(aliceRoot, bobRoot))
        assertEquals(DirectConversationsTest.ID, canonicalDmId)

        val root = Files.createTempDirectory("vn-unstarted-dm").toFile()
        var failSendReason: String? = "conversation_absent"
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]?.jsonPrimitive?.content
                val reason = failSendReason
                if (method == "conversation.send" && reason != null) {
                    json(
                        """{"code":1,"reason_code":"$reason",""" +
                            """"response":{"kind":"error","error":{"code":1,"name":"InvalidArgument",""" +
                            """"reason":"$reason","reason_code":"$reason"}}}"""
                    )
                } else {
                    null
                }
            }
            onSubmitted = { frame ->
                completionCode = 0
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.enable" -> json("""{"enabled":true,"source":"node","authority_generation":1}""")
                    "attachment.limits" -> json("""{"max_devices":64,"encoded_ceiling":60000}""")
                    "attachment.prepare.begin" -> json(
                        """{"prepare_id":"p-dm-1","generation":1,"max_chunk":524288,"state":"accepting","accepted_through":0}"""
                    )
                    "attachment.prepare.chunk", "attachment.prepare.finish" -> json("""{"prepare_id":"p-dm-1","state":"accepted"}""")
                    "conversation.send" -> json(
                        """{"message_id":"m-first-vn","conversation_id":"$canonicalDmId","delivery_state":"submitted"}"""
                    )
                    else -> json("{}")
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/vn-unstarted", "a".repeat(64)) as org.ramflux.sdk.CoreResult.Success).value
        try {
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {})
            repo.gate.open("a")
            val bars = List(64) { 35 }
            val voiceFile = File(repo.outbox("a"), "first-voice.m4a").apply { writeBytes(ByteArray(2_048) { 7 }) }
            val staged = StagedMedia(
                file = voiceFile,
                fileName = "first-voice.m4a",
                mime = "audio/mp4",
                durationMs = 2_400L,
                voiceNote = true,
                waveform = bars
            )

            // 1. Negative control: when Core rejects an unaccepted/absent DM with InvalidArgument + conversation_absent,
            // repo.send surfaces the exact reason_code ("conversation_absent") rather than masking it as "InvalidArgument".
            val refused = repo.send("a", MediaDestination(canonicalDmId, null), "", listOf(staged), "op-unstarted-1")
            assertTrue(refused is ClientResult.Failed)
            val problem = (refused as ClientResult.Failed).problem
            assertEquals("conversation_absent", MediaRefusals.code(problem))
            assertTrue(SendRefusals.isDefinite(MediaRefusals.code(problem)))

            // 2. Positive control: once the direct conversation exists for the accepted contact, first-message voice note
            // addresses canonical dm:<blake3> in both attachment.prepare.begin and conversation.send with zero unknown keys.
            failSendReason = null
            val accepted = repo.send("a", MediaDestination(canonicalDmId, null), "", listOf(staged), "op-unstarted-2")
            assertTrue(accepted is ClientResult.Ready)

            val beginBody = abi.submitted
                .last { it["method"]?.jsonPrimitive?.content == "attachment.prepare.begin" }["body"]!!.jsonObject
            assertEquals("dm", beginBody["kind"]?.jsonPrimitive?.content)
            assertEquals(canonicalDmId, beginBody["peer"]?.jsonPrimitive?.content)

            val sendBody = abi.submitted
                .last { it["method"]?.jsonPrimitive?.content == "conversation.send" }["body"]!!.jsonObject
            assertEquals(canonicalDmId, sendBody["conversation_id"]?.jsonPrimitive?.content)
            assertEquals("", sendBody["text"]?.jsonPrimitive?.content)
            assertEquals(setOf("conversation_id", "text", "prepares"), sendBody.keys)
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    private fun json(raw: String): JsonObject = kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonObject
}
