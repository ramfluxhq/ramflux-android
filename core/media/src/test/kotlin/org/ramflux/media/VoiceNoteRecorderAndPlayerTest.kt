// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.VoiceNoteSpec

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceNoteRecorderAndPlayerTest {
    private class FakeDiskVoiceRecorderEngine(private val dir: File) : VoiceRecorderEngine {
        var nextAmplitude = 12_000
        var startAllowed = true
        var startedCount = 0
        var pausedCount = 0
        var resumedCount = 0
        var interruptionHook: (() -> Unit)? = null
        private var currentFile: File? = null

        override fun start(onInterruption: () -> Unit): Boolean {
            if (!startAllowed) return false
            startedCount++
            interruptionHook = onInterruption
            dir.mkdirs()
            currentFile = File(dir, "rec-$startedCount.m4a").apply {
                writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x4D, 0x34, 0x41, 0x20))
            }
            return true
        }

        override fun pollMaxAmplitude(): Int = nextAmplitude

        override fun pause(): Boolean {
            pausedCount++
            return currentFile?.isFile == true
        }

        override fun resume(): Boolean {
            resumedCount++
            return currentFile?.isFile == true
        }

        override fun preparePreviewFile(): File? = currentFile?.takeIf { it.isFile }

        override fun finalize(durationMs: Long, rawAmplitudes: List<Int>): VoiceRecordOutcome {
            if (durationMs < VoiceNoteSpec.MIN_DURATION_MS) {
                cancelAndDelete()
                return VoiceRecordOutcome.TooShort
            }
            val out = currentFile ?: return VoiceRecordOutcome.Failed
            currentFile = null
            return VoiceRecordOutcome.Ready(
                file = out,
                fileName = "voice-test.m4a",
                mime = VoiceNoteSpec.RECORDING_MIME,
                durationMs = durationMs,
                waveform = VoiceNoteSpec.normalizeAmplitudes(rawAmplitudes)
            )
        }

        override fun cancelAndDelete() {
            currentFile?.delete()
            currentFile = null
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    @Test fun holdAndReleaseAtOrAbove500MsFinalizesAndSends64BarVoiceNote() {
        val dir = Files.createTempDirectory("vn-hold-send").toFile()
        try {
            var nowMs = 1_000L
            val sent = mutableListOf<VoiceRecordOutcome.Ready>()
            var tooShortCount = 0
            val engine = FakeDiskVoiceRecorderEngine(dir)
            val controller = VoiceRecordingController(
                engine = engine,
                scope = TestScope(),
                clockMs = { nowMs },
                pollIntervalMs = 0L,
                onSend = { sent += it },
                onTooShort = { tooShortCount++ }
            )

            assertEquals(VoiceStartDecision.STARTED, controller.onPressStart(hasMicPermission = true))
            assertTrue(controller.state.value is VoiceRecordingState.RecordingHeld)

            val pattern = listOf(2_000, 8_000, 18_000, 24_000, 6_000, 15_000)
            pattern.forEach { amp ->
                nowMs += 220L
                engine.nextAmplitude = amp
                controller.sampleOnce()
            }

            val decision = controller.onPressRelease()
            assertTrue(decision is VoiceFinalizeDecision.Sent)
            assertEquals(0, tooShortCount)
            assertEquals(1, sent.size)
            val ready = sent.single()
            assertEquals(1_320L, ready.durationMs)
            assertEquals("audio/mp4", ready.mime)
            assertEquals(64, ready.waveform.size)
            assertTrue(ready.waveform.all { it in 0..100 })
            assertTrue(ready.file.isFile)
            assertEquals(VoiceRecordingState.Idle, controller.state.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun accidentalTapUnder500MsDiscardsImmediatelyDeletesTempFileAndEmitsHint() {
        val dir = Files.createTempDirectory("vn-short-tap").toFile()
        try {
            var nowMs = 5_000L
            val sent = mutableListOf<VoiceRecordOutcome.Ready>()
            var tooShortHints = 0
            val engine = FakeDiskVoiceRecorderEngine(dir)
            val controller = VoiceRecordingController(
                engine = engine,
                scope = TestScope(),
                clockMs = { nowMs },
                pollIntervalMs = 0L,
                onSend = { sent += it },
                onTooShort = { tooShortHints++ }
            )

            assertEquals(VoiceStartDecision.STARTED, controller.onPressStart(hasMicPermission = true))
            assertEquals(1, dir.listFiles()?.size ?: 0)

            nowMs += 340L
            controller.sampleOnce()
            val decision = controller.onPressRelease()

            assertEquals(VoiceFinalizeDecision.DiscardedTooShort, decision)
            assertTrue("sub-500ms tap must never send", sent.isEmpty())
            assertEquals(1, tooShortHints)
            assertEquals("temp .m4a file must be deleted with zero residue", 0, dir.listFiles()?.size ?: 0)
            assertEquals(VoiceRecordingState.Idle, controller.state.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun slideLeftPastThresholdCancelsAndDeletesTempFileImmediately() {
        val dir = Files.createTempDirectory("vn-slide-cancel").toFile()
        try {
            var nowMs = 10_000L
            val sent = mutableListOf<VoiceRecordOutcome.Ready>()
            val engine = FakeDiskVoiceRecorderEngine(dir)
            val controller = VoiceRecordingController(
                engine = engine,
                scope = TestScope(),
                clockMs = { nowMs },
                pollIntervalMs = 0L,
                onSend = { sent += it }
            )

            controller.onPressStart(hasMicPermission = true)
            nowMs += 900L
            controller.sampleOnce()

            assertEquals(VoiceDragOutcome.TRACKING, controller.onDrag(-50f, 0f, cancelThresholdPx = 120f, lockThresholdPx = 90f))
            val held = controller.state.value as VoiceRecordingState.RecordingHeld
            assertEquals(50f / 120f, held.cancelProgress, 0.001f)

            assertEquals(VoiceDragOutcome.CANCELLED, controller.onDrag(-125f, 0f, cancelThresholdPx = 120f, lockThresholdPx = 90f))
            assertEquals(VoiceRecordingState.Idle, controller.state.value)
            assertTrue(sent.isEmpty())
            assertEquals("cancelled recording must leave zero temp files", 0, dir.listFiles()?.size ?: 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun slideUpLocksHandsFreeSupportsPausePreviewResumeAndSend() {
        val dir = Files.createTempDirectory("vn-lock-flow").toFile()
        try {
            var nowMs = 20_000L
            val sent = mutableListOf<VoiceRecordOutcome.Ready>()
            val engine = FakeDiskVoiceRecorderEngine(dir)
            val controller = VoiceRecordingController(
                engine = engine,
                scope = TestScope(),
                clockMs = { nowMs },
                pollIntervalMs = 0L,
                onSend = { sent += it }
            )

            controller.onPressStart(hasMicPermission = true)
            nowMs += 800L
            engine.nextAmplitude = 10_000
            controller.sampleOnce()

            assertEquals(VoiceDragOutcome.LOCKED, controller.onDrag(0f, -95f, cancelThresholdPx = 120f, lockThresholdPx = 90f))
            assertTrue(controller.state.value is VoiceRecordingState.RecordingLocked)
            // Releasing finger after locking must NOT send prematurely!
            assertEquals(VoiceFinalizeDecision.Ignored, controller.onPressRelease())
            assertTrue(sent.isEmpty())

            nowMs += 400L
            assertTrue(controller.pauseLocked())
            val paused = controller.state.value as VoiceRecordingState.PausedLocked
            assertEquals(1_200L, paused.elapsedMs)
            assertEquals(64, paused.waveform.size)
            assertTrue(controller.preparePreviewFile()?.isFile == true)

            // Paused idle gap (3 seconds) must NOT inflate recording duration!
            nowMs += 3_000L
            assertTrue(controller.resumeLocked())
            assertTrue(controller.state.value is VoiceRecordingState.RecordingLocked)
            nowMs += 600L
            engine.nextAmplitude = 20_000
            controller.sampleOnce()

            val decision = controller.sendLocked()
            assertTrue(decision is VoiceFinalizeDecision.Sent)
            assertEquals(1_800L, sent.single().durationMs)
            assertEquals(1, engine.pausedCount)
            assertEquals(1, engine.resumedCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun backgroundOrCallInterruptionPausesIntoLockedDraftAndNeverAutoSends() {
        val dir = Files.createTempDirectory("vn-interruption").toFile()
        try {
            var nowMs = 30_000L
            val sent = mutableListOf<VoiceRecordOutcome.Ready>()
            val engine = FakeDiskVoiceRecorderEngine(dir)
            val controller = VoiceRecordingController(
                engine = engine,
                scope = TestScope(),
                clockMs = { nowMs },
                pollIntervalMs = 0L,
                onSend = { sent += it }
            )

            controller.onPressStart(hasMicPermission = true)
            nowMs += 1_100L
            controller.sampleOnce()

            // Simulate OS audio focus loss / phone call / ON_STOP backgrounding while finger is held:
            engine.interruptionHook?.invoke()
            val draft = controller.state.value as VoiceRecordingState.PausedLocked
            assertEquals(1_100L, draft.elapsedMs)
            assertTrue("interruption must never auto-send a truncated voice clip", sent.isEmpty())
            assertTrue("recorded audio file must remain preserved in PausedLocked draft", draft.previewFile?.isFile == true)

            // User discards the draft explicitly -> file deleted cleanly.
            controller.cancelHeldOrLocked()
            assertEquals(VoiceRecordingState.Idle, controller.state.value)
            assertEquals(0, dir.listFiles()?.size ?: 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun missingPermissionOrActiveCallRefusesStartWithoutTouchingEngine() {
        val dir = Files.createTempDirectory("vn-guards").toFile()
        try {
            var permPrompts = 0
            var callHints = 0
            val engine = FakeDiskVoiceRecorderEngine(dir)
            val controller = VoiceRecordingController(
                engine = engine,
                scope = TestScope(),
                pollIntervalMs = 0L,
                onPermissionRequired = { permPrompts++ },
                onCallActive = { callHints++ }
            )

            assertEquals(VoiceStartDecision.PERMISSION_REQUIRED, controller.onPressStart(hasMicPermission = false))
            assertEquals(1, permPrompts)
            assertEquals(0, engine.startedCount)

            assertEquals(VoiceStartDecision.CALL_ACTIVE, controller.onPressStart(hasMicPermission = true, isCallActive = true))
            assertEquals(1, callHints)
            assertEquals(0, engine.startedCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun audioContainerSnifferAndSpeedStepsCoverM4aOggAacAndNegativeControls() {
        val m4aHeader = byteArrayOf(0x00, 0x00, 0x00, 0x20, 0x66, 0x74, 0x79, 0x70, 0x4D, 0x34, 0x41, 0x20)
        val oggHeader = byteArrayOf(0x4F, 0x67, 0x67, 0x53, 0x00, 0x02, 0x00, 0x00)
        val aacAdtsHeader = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte())
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        assertEquals("audio/mp4", AudioContainerSniffer.sniffMime(m4aHeader))
        assertEquals("audio/ogg", AudioContainerSniffer.sniffMime(oggHeader))
        assertEquals("audio/aac", AudioContainerSniffer.sniffMime(aacAdtsHeader))
        assertNull("PNG bytes must never sniff as audio", AudioContainerSniffer.sniffMime(pngHeader))

        val tempDir = Files.createTempDirectory("vn-sniff").toFile()
        try {
            val extensionlessOgg = File(tempDir, "ab89cd01ef23").apply { writeBytes(oggHeader) }
            assertEquals("audio/ogg", AudioContainerSniffer.resolveMime(extensionlessOgg, "application/octet-stream"))
        } finally {
            tempDir.deleteRecursively()
        }

        val s1 = VoicePlaybackSpeed.ONE_X
        val s2 = VoicePlaybackSpeed.next(s1)
        val s3 = VoicePlaybackSpeed.next(s2)
        val s4 = VoicePlaybackSpeed.next(s3)
        assertEquals("1x", VoicePlaybackSpeed.label(s1))
        assertEquals(1.5f, s2, 0.001f)
        assertEquals("1.5x", VoicePlaybackSpeed.label(s2))
        assertEquals(2.0f, s3, 0.001f)
        assertEquals("2x", VoicePlaybackSpeed.label(s3))
        assertEquals(1.0f, s4, 0.001f)

        // Non-finite speed guard: NaN / Infinity must default safely to 1x (never fall through to "2x").
        assertEquals("1x", VoicePlaybackSpeed.label(Float.NaN))
        assertEquals("1x", VoicePlaybackSpeed.label(Float.POSITIVE_INFINITY))
        assertEquals(1.5f, VoicePlaybackSpeed.next(Float.NaN), 0.001f)
    }

    @Test fun nonFiniteDragInputsAndZeroDurationPlayerQueriesNeverProduceNaN() {
        val dir = Files.createTempDirectory("vn-nan-safety").toFile()
        try {
            val engine = FakeDiskVoiceRecorderEngine(dir)
            val controller = VoiceRecordingController(
                engine = engine,
                scope = TestScope(),
                clockMs = { 1_000L },
                pollIntervalMs = 0L
            )
            assertEquals(VoiceStartDecision.STARTED, controller.onPressStart(hasMicPermission = true))

            // Non-finite drag deltas and zero/NaN thresholds must keep held progress values strictly finite.
            assertEquals(VoiceDragOutcome.TRACKING, controller.onDrag(Float.NaN, -20f, Float.NaN, 0f))
            val heldAfterNaN = controller.state.value as VoiceRecordingState.RecordingHeld
            assertTrue(heldAfterNaN.cancelProgress.isFinite())
            assertTrue(heldAfterNaN.lockProgress.isFinite())
            assertTrue(heldAfterNaN.dragOffsetX.isFinite())

            assertEquals(VoiceDragOutcome.TRACKING, controller.onDrag(-0.5f, -0.25f, Float.NaN, 0f))
            val heldZeroThresh = controller.state.value as VoiceRecordingState.RecordingHeld
            assertTrue(heldZeroThresh.cancelProgress.isFinite())
            assertTrue(heldZeroThresh.lockProgress.isFinite())

            // Zero-duration player query must return finite 0f without division by zero.
            val player = VoiceNotePlayerController { throw AssertionError("lazy player must not instantiate on idle query") }
            assertEquals(0f, player.progressFor("vn-0", 0L), 0f)
            assertEquals(0f, player.progressFor("vn-0", null), 0f)
            player.seekToFraction("vn-0", Float.NaN, path = null, fallbackDurationMs = 0L)
            assertEquals(0f, player.progressFor("vn-0", 0L), 0f)
        } finally {
            dir.deleteRecursively()
        }
    }
}
