// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceNoteMetadataTest {
    @Test fun dmTopLevelVoiceNoteAndPlayedFlagParseWithoutPlaceholder() {
        val bars = (0 until 64).map { (it * 100) / 63 }
        val barsJson = bars.joinToString(",")
        val raw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c","messages":[""" +
                """{"id":"vn-1","conversation_id":"c","kind":"message","state":"content","hlc_ms":1700000000000,""" +
                """"is_own":false,"text":null,"voice_played":false,"author":{"device_id":"peer","display_name":"Alice"},""" +
                """"voice_note":{"object_id":"obj-vn-1","mime_type":"audio/mp4","size":49152,"duration_ms":12400,""" +
                """"duration_text":"0:12","waveform":[$barsJson]},""" +
                """"media":[{"index":0,"object_id":"obj-vn-1","file_name":"voice-1700000000.m4a","mime_type":"audio/mp4",""" +
                """"size":49152,"duration_ms":12400,"voice_note":true,"waveform":[$barsJson]}]}]}"""
            ).toByteArray()

        val entry = (MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(raw))) as CoreResult.Success)
            .value.single() as MessageHistoryEntry
        assertFalse("captionless voice note must not become an unknown-content placeholder", entry.placeholder)
        assertNull(entry.text)
        assertFalse(entry.voicePlayed)
        val vn = checkNotNull(entry.voiceNote)
        assertEquals("obj-vn-1", vn.objectId)
        assertEquals("audio/mp4", vn.mimeType)
        assertEquals(49_152L, vn.size)
        assertEquals(12_400L, vn.durationMs)
        assertEquals("0:12", vn.durationText)
        assertEquals(bars, vn.waveform)
        val att = entry.attachments.single()
        assertTrue(att.voiceNote)
        assertEquals(12_400L, att.durationMs)
        assertEquals(bars, att.waveform)
    }

    @Test fun dmMediaFallbackAndRegularAudioNegativeControlStayDistinct() {
        val raw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c","messages":[""" +
                """{"id":"vn-fallback","conversation_id":"c","kind":"message","state":"content","hlc_ms":10000,""" +
                """"voice_played":true,"author":{"device_id":"peer"},""" +
                """"media":[{"index":0,"object_id":"obj-ogg","file_name":"voice.ogg","mime_type":"audio/ogg",""" +
                """"size":8192,"duration_ms":850,"voice_note":true,"waveform":[5,40,90]}]},""" +
                """{"id":"regular-file","conversation_id":"c","kind":"message","state":"content","hlc_ms":11000,""" +
                """"author":{"device_id":"peer"},""" +
                """"media":[{"index":0,"object_id":"obj-mp3","file_name":"song.mp3","mime_type":"audio/mpeg",""" +
                """"size":102400,"duration_ms":180000}]}]}"""
            ).toByteArray()

        val rows = (MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(raw))) as CoreResult.Success)
            .value.filterIsInstance<MessageHistoryEntry>()
        assertEquals(2, rows.size)

        val fallback = rows[0]
        assertTrue(fallback.voicePlayed)
        assertNotNull("media[i].voice_note == true must synthesize TimelineVoiceNote fallback", fallback.voiceNote)
        assertEquals("audio/ogg", fallback.voiceNote?.mimeType)
        assertEquals(listOf(5, 40, 90), fallback.attachments.single().waveform)
        assertTrue(fallback.attachments.single().voiceNote)

        // Negative control: regular audio file attachment without `voice_note: true` must NOT be classified as a voice note.
        val regular = rows[1]
        assertFalse(regular.placeholder)
        assertNull(regular.voiceNote)
        assertFalse(regular.voicePlayed)
        assertFalse(regular.attachments.single().voiceNote)
        assertNull(regular.attachments.single().waveform)
    }

    @Test fun oversizedOrMalformedWaveformIsRejectedFailClosed() {
        val tooMany = (0 until 101).joinToString(",") { "50" }
        val raw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"c","messages":[""" +
                """{"id":"vn-bad-wave","conversation_id":"c","kind":"message","state":"content","hlc_ms":12000,""" +
                """"author":{"device_id":"peer"},""" +
                """"media":[{"index":0,"object_id":"obj-1","file_name":"voice.m4a","mime_type":"audio/mp4",""" +
                """"size":4096,"duration_ms":2000,"voice_note":true,"waveform":[$tooMany]}]}]}"""
            ).toByteArray()

        val row = (MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(raw))) as CoreResult.Success)
            .value.single() as MessageHistoryEntry
        assertTrue(row.attachments.single().voiceNote)
        assertNull("waveform exceeding 100 wire bars must be dropped", row.attachments.single().waveform)
    }

    @Test fun mlsTimelineAttachmentAndGroupListLastPostParseVoiceNoteFields() {
        val author = """{"anchor":"peer-a","display":"Bob","ai_flag":false,"is_me":false}"""
        val timelineRaw = (
            """{"posts":[{"post_id":"p-voice","log_seq":7,"kind":"voice_note","state":"sent","appended_at":1700000000000,""" +
                """"author":$author,""" +
                """"attachments":[{"attachment_id":"att-v7","name":"voice-7.ogg","mime_type":"audio/ogg","size":16384,""" +
                """"duration_ms":5200,"duration_text":"0:05","voice_note":true,"voice_played":true,"waveform":[12,64,100]}]},""" +
                """{"post_id":"p-doc","log_seq":8,"kind":"attachment","state":"sent","appended_at":1700000001000,""" +
                """"author":$author,""" +
                """"attachments":[{"attachment_id":"att-d8","name":"notes.pdf","mime":"application/pdf","size":2048}]}],""" +
                """"floor_log_seq":7,"last_log_seq":8,"more":false}"""
            ).toByteArray()
        val window = (MlsGroupMetadataReader.history(SecretReply(SecretBytes.take(timelineRaw))) as CoreResult.Success).value
        assertEquals(2, window.posts.size)
        val voiceAtt = window.posts[0].attachments.single()
        assertEquals(MlsPostKind.ATTACHMENT, window.posts[0].kind)
        assertTrue(voiceAtt.voiceNote)
        assertTrue(voiceAtt.voicePlayed)
        assertEquals(5_200L, voiceAtt.durationMs)
        assertEquals("0:05", voiceAtt.durationText)
        assertEquals(listOf(12, 64, 100), voiceAtt.waveform)

        // Negative control: PDF attachment keeps voiceNote=false and voicePlayed=false.
        val docAtt = window.posts[1].attachments.single()
        assertFalse(docAtt.voiceNote)
        assertFalse(docAtt.voicePlayed)
        assertNull(docAtt.durationMs)
        assertNull(docAtt.waveform)

        val groupsRaw = (
            """{"groups":[{"group_id":"g1","name":"Voice Team","tier":1000,"members":4,"leaves":4,"agents":0,""" +
                """"approval":false,"my_role":"member","push":"all","catch_up":{"state":"idle"},""" +
                """"privacy_delay":{"send_after":null},"last_log_seq":7,"read_log_seq":6,"unread":1,"unread_mentions":0,""" +
                """"last_post":{"log_seq":7,"kind":"voice_note","author":$author,""" +
                """"voice_note":true,"duration_ms":750,"duration_text":"0:01"}}]}"""
            ).toByteArray()
        val group = (MlsGroupMetadataReader.list(SecretReply(SecretBytes.take(groupsRaw))) as CoreResult.Success).value.groups.single()
        val lastPost = checkNotNull(group.lastPost)
        assertTrue(lastPost.voiceNote)
        assertEquals(750L, lastPost.durationMs)
        assertEquals("0:01", lastPost.durationText)
    }

    @Test fun conversationDirectoryParsesVoiceNotePreviewAndKeepsGenericAttachmentDistinct() {
        val dirRaw = (
            """{"conversations":[""" +
                """{"id":"c-voice","title":"Alice","unread_count":1,"is_unread":true,"hidden":false,"muted":false,"archived":false,""" +
                """"preview":{"kind":"voice_note","voice_note":true,"duration_ms":12400,"duration_text":"0:12"}},""" +
                """{"id":"c-file","title":"Bob","unread_count":0,"is_unread":false,"hidden":false,"muted":false,"archived":false,""" +
                """"preview":{"kind":"attachment"}}],"next_cursor":null}"""
            ).toByteArray()
        val page = (ConversationDirectoryMetadataReader.read(SecretReply(SecretBytes.take(dirRaw))) as CoreResult.Success).value
        assertEquals(2, page.rows.size)
        assertTrue(page.rows[0].previewVoiceNote)
        assertEquals(12_400L, page.rows[0].previewDurationMs)
        assertEquals("0:12", page.rows[0].previewDurationText)

        // Negative control: regular attachment preview must not set previewVoiceNote.
        assertFalse(page.rows[1].previewVoiceNote)
        assertNull(page.rows[1].previewDurationMs)
        assertNull(page.rows[1].previewDurationText)
    }

    @Test fun dmNotepadAndMlsHydrateVoiceTranscriptStreamEventsAndFailClosedOnMalformedReplies() {
        // 1. DM & Notepad hydration from top-level and attachment-level voice_transcript; tombstone drops transcript.
        val dmRaw = (
            """{"schema":"ramflux.message.read_model.v1","conversation_id":"notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","messages":[""" +
                """{"id":"vn-top","conversation_id":"notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","kind":"message","state":"content",""" +
                """"hlc_ms":1700000000000,"is_own":true,"voice_note":{"mime_type":"audio/ogg","size":8192,"duration_ms":4200},""" +
                """"voice_transcript":{"status":"ready","text":"下午三点产品评审。","language":"zh","model_pack":"zh","transcribed_at_ms":1798700000123}},""" +
                """{"id":"vn-media","conversation_id":"notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","kind":"message","state":"content",""" +
                """"hlc_ms":1700000001000,"is_own":false,"media":[{"index":0,"file_name":"v.m4a","mime_type":"audio/mp4","size":4096,""" +
                """"duration_ms":2100,"voice_note":true,"voice_transcript":{"status":"no_speech","text":"","transcribed_at_ms":1798700000456}}]},""" +
                """{"id":"vn-deleted","conversation_id":"notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","kind":"message","state":"tombstone",""" +
                """"hlc_ms":1700000002000,"is_own":true,""" +
                """"voice_transcript":{"status":"ready","text":"should never survive tombstone","language":"en"}}]}"""
            ).toByteArray()
        val dmRows = (MessageHistoryMetadataReader.read(SecretReply(SecretBytes.take(dmRaw))) as CoreResult.Success)
            .value.filterIsInstance<MessageHistoryEntry>()
        assertEquals(3, dmRows.size)
        val topTranscript = checkNotNull(dmRows[0].voiceTranscript)
        assertEquals("ready", topTranscript.status)
        assertEquals("下午三点产品评审。", topTranscript.text)
        assertEquals("zh", topTranscript.language)
        assertEquals("zh", topTranscript.modelPack)
        assertEquals(1_798_700_000_123L, topTranscript.transcribedAtMs)
        assertFalse("toString must redact transcript plaintext", topTranscript.toString().contains("下午"))
        assertEquals("下午三点产品评审。", dmRows[0].attachments.single().voiceTranscript?.text)

        val noSpeechTranscript = checkNotNull(dmRows[1].voiceTranscript)
        assertEquals("no_speech", noSpeechTranscript.status)
        assertEquals("", noSpeechTranscript.text)

        assertTrue(dmRows[2].deleted)
        assertNull("deleted tombstone row must never expose voiceTranscript", dmRows[2].voiceTranscript)

        // 2. MLS group.history hydration from both post["voice_transcript"] and post["attachments"][i]["voice_transcript"].
        val author = """{"anchor":"peer-a","display":"Alice","ai_flag":false,"is_me":false}"""
        val mlsRaw = (
            """{"posts":[""" +
                """{"post_id":"p-top","log_seq":11,"kind":"voice_note","state":"sent","appended_at":1700000010000,"author":$author,""" +
                """"voice_transcript":{"status":"ready","text":"Hello from MLS top-level.","language":"en","model_pack":"en-ru-uk","transcribed_at_ms":1798700010000},""" +
                """"attachments":[{"attachment_id":"a11","name":"v11.ogg","mime":"audio/ogg","size":8192,"duration_ms":3100,"voice_note":true}]},""" +
                """{"post_id":"p-att","log_seq":12,"kind":"attachment","state":"sent","appended_at":1700000011000,"author":$author,""" +
                """"attachments":[{"attachment_id":"a12","name":"v12.m4a","mime":"audio/mp4","size":9000,"duration_ms":2800,"voice_note":true,""" +
                """"voice_transcript":{"status":"ready","text":"群组附件级转写文本","language":"zh","model_pack":"zh","transcribed_at_ms":1798700011000}}]},""" +
                """{"post_id":"p-del","log_seq":13,"kind":"voice_note","state":"deleted","appended_at":1700000012000,"author":$author,""" +
                """"voice_transcript":{"status":"ready","text":"deleted secret","language":"en"},""" +
                """"attachments":[{"attachment_id":"a13","name":"v13.ogg","mime":"audio/ogg","size":4000,"voice_note":true}]}],""" +
                """"floor_log_seq":11,"last_log_seq":13,"more":false}"""
            ).toByteArray()
        val mlsHistory = (MlsGroupMetadataReader.history(SecretReply(SecretBytes.take(mlsRaw))) as CoreResult.Success).value
        assertEquals("Hello from MLS top-level.", mlsHistory.posts[0].voiceTranscript?.text)
        assertEquals("Hello from MLS top-level.", mlsHistory.posts[0].attachments.single().voiceTranscript?.text)
        assertEquals("群组附件级转写文本", mlsHistory.posts[1].voiceTranscript?.text)
        assertEquals("群组附件级转写文本", mlsHistory.posts[1].attachments.single().voiceTranscript?.text)
        assertNull("deleted MLS post must scrub voiceTranscript", mlsHistory.posts[2].voiceTranscript)
        assertNull(mlsHistory.posts[2].attachments.single().voiceTranscript)

        // 3. Stream event parsing (`voice.transcript.updated`) for DM and MLS (with null group seq to preserve group.event cursor).
        val dmStreamRaw = (
            """{"method":"voice.transcript.updated","seq":99,"body":{"conversation_id":"dm:c1","message_id":"m-42",""" +
                """"status":"downloading_model","phase":"downloading_model","progress_pct":45}}"""
            ).toByteArray()
        val dmSignal = MessageHistoryMetadataReader.signal(SecretReply(SecretBytes.take(dmStreamRaw)), 0L)
        assertTrue(dmSignal.transient)
        assertEquals("dm:c1", dmSignal.conversationId)
        assertEquals("downloading_model", dmSignal.voiceTranscript?.phase)
        assertEquals(45, dmSignal.voiceTranscript?.progressPct)

        val mlsStreamRaw = (
            """{"method":"voice.transcript.updated","seq":105,"body":{"conversation_id":"mls:g-team","group_id":"g-team",""" +
                """"message_id":"p-top","status":"ready","phase":"transcribing","text":"Updated group transcript","language":"en"}}"""
            ).toByteArray()
        val mlsEvent = MlsGroupMetadataReader.event(SecretReply(SecretBytes.take(mlsStreamRaw))) as MlsEventMetadata.VoiceTranscript
        assertEquals("g-team", mlsEvent.groupId)
        assertEquals("p-top", mlsEvent.postId)
        assertNull("voice.transcript.updated must not overwrite group.event seq cursor", mlsEvent.seq)
        assertEquals("Updated group transcript", mlsEvent.update.text)

        // 4. Negative controls: empty "ready" text or bogus status in conversation.transcribe_voice reply must fail closed.
        val emptyReady = """{"conversation_id":"c","message_id":"m","status":"ready","text":"   "}""".toByteArray()
        assertTrue(
            "ready status with blank text must fail closed",
            MessageHistoryMetadataReader.voiceTranscript(SecretReply(SecretBytes.take(emptyReady))) is CoreResult.Failure
        )
        val bogusStatus = """{"conversation_id":"c","message_id":"m","status":"hallucinated","text":"x"}""".toByteArray()
        assertTrue(
            MessageHistoryMetadataReader.voiceTranscript(SecretReply(SecretBytes.take(bogusStatus))) is CoreResult.Failure
        )
    }
}
