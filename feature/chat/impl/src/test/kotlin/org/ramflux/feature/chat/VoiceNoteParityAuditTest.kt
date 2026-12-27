// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.MediaRefusals
import org.ramflux.data.MediaTransfers
import org.ramflux.data.SendRefusals

class VoiceNoteParityAuditTest {
    @Test fun deterministicRefusalClassifierAndCodeExtractorHandleCAbiGenericStatusAndCamelCase() {
        val deterministicCases = listOf(
            "conversation_absent",
            "ConversationAbsent",
            "contact_request_pending",
            "ContactRequestPending",
            "reach_closed",
            "ReachClosed",
            "recipient_blocked",
            "RecipientBlocked",
            "peer_upgrade_required",
            "PeerUpgradeRequired",
            "not_a_contact",
            "NotAContact"
        )
        for (reason in deterministicCases) {
            // Real C-ABI envelope shape: generic statusName ("InvalidArgument" / "FailedPrecondition") + specific check (reason_code).
            val cAbiProblem = ClientProblem(
                kind = ClientFailureKind.FAILED,
                code = 1,
                outcome = ClientOutcome.NONE,
                statusName = "InvalidArgument",
                check = reason
            )
            assertEquals("must extract specific check over generic InvalidArgument", reason, MediaRefusals.code(cAbiProblem))
            assertEquals(reason, SendRefusals.code(cAbiProblem))
            assertTrue("$reason must be recognized as deterministic refusal", isDeterministicSendRefusal(cAbiProblem))
            assertTrue(
                "$reason must be recognized as definite pre-delivery refusal",
                SendRefusals.isDefinite(MediaRefusals.code(cAbiProblem))
            )
        }

        // Preserve device-local stop sentinel priority even when check is populated.
        val stopped = ClientProblem(
            kind = ClientFailureKind.FAILED,
            code = 1,
            outcome = ClientOutcome.NONE,
            statusName = MediaTransfers.STOPPED_HERE,
            check = "cancelled"
        )
        assertEquals(MediaTransfers.STOPPED_HERE, MediaRefusals.code(stopped))

        // Negative controls: transient transport / reconciliation / backpressure errors must NEVER be classified deterministic or definite.
        val transientCases = listOf(
            ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = "Unavailable", check = "unavailable"),
            ClientProblem(
                ClientFailureKind.FAILED,
                18,
                ClientOutcome.NONE,
                statusName = "AccountBusy",
                check = "account_command_backpressure"
            ),
            ClientProblem(
                ClientFailureKind.FAILED,
                18,
                ClientOutcome.UNKNOWN,
                statusName = "Aborted",
                check = SendRefusals.RECONCILE
            ),
            ClientProblem(
                ClientFailureKind.FAILED,
                4,
                ClientOutcome.UNKNOWN,
                statusName = "Unavailable",
                check = SendRefusals.NETWORKING_PENDING
            )
        )
        for (transient in transientCases) {
            assertFalse("transient $transient must not be deterministic refusal", isDeterministicSendRefusal(transient))
            assertFalse(
                "transient $transient must not be definite refusal",
                SendRefusals.isDefinite(MediaRefusals.code(transient))
            )
        }
    }

    @Test fun waveformScrubberProgressAndAccessibilityHelpersSanitizeNaNInfinityAndZeroDuration() {
        // NaN and +/-Infinity must sanitize to 0f / "0%" and never crash ProgressBarRangeInfo or roundToInt().
        for (nonFinite in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
            val sanitized = sanitizeUnitProgress(nonFinite)
            assertTrue("sanitized progress for $nonFinite must be finite", sanitized.isFinite())
            assertEquals(0f, sanitized, 0f)
            val pct = formatScrubberAccessibilityPercent(nonFinite)
            assertEquals("0%", pct)
            assertFalse(pct.lowercase().contains("nan"))
            val rangeInfo = ProgressBarRangeInfo(current = sanitized, range = 0f..1f)
            assertEquals(0f, rangeInfo.current, 0f)
        }

        // Clamping & sensitivity controls: real progress values map accurately and differ from 0%.
        assertEquals(0f, sanitizeUnitProgress(-0.4f), 0f)
        assertEquals(1f, sanitizeUnitProgress(1.8f), 0f)
        assertEquals(0.426f, sanitizeUnitProgress(0.426f), 0.0001f)
        assertEquals("43%", formatScrubberAccessibilityPercent(0.426f))
        assertEquals("100%", formatScrubberAccessibilityPercent(1.25f))
        assertNotEquals(formatScrubberAccessibilityPercent(0f), formatScrubberAccessibilityPercent(0.5f))

        // Zero / negative duration clock formatting safety vs sub-second ceiling positive control.
        assertEquals("0:00", formatVoiceClock(0L, ceilSubSecond = false))
        assertEquals("0:00", formatVoiceClock(0L, ceilSubSecond = true))
        assertEquals("0:00", formatVoiceClock(-250L, ceilSubSecond = true))
        assertEquals("0:01", formatVoiceClock(1L, ceilSubSecond = true))
    }

    @Test fun slideLeftToCancelClipsAndFadesLiveAmplitudeStripPreventingTextOverlap() {
        // at rest (0 drag), full strip width and 1.0f alpha are shown.
        assertEquals(1f, computeLiveWaveSlideAlpha(cancelProgress = 0f, slideOffsetPx = 0, cancelThresholdPx = 120f), 0f)
        assertEquals(180f, computeLiveWaveClipRightPx(stripWidthPx = 180f, slideOffsetPx = 0), 0f)

        // Mid-drag left (-30px offset, 0.25 progress): clip boundary shrinks by exact 30px intrusion and alpha fades < 0.5f.
        val midAlpha = computeLiveWaveSlideAlpha(cancelProgress = 0.25f, slideOffsetPx = -30, cancelThresholdPx = 120f)
        assertTrue("mid-drag alpha must fade below 0.5f, got $midAlpha", midAlpha in 0.01f..0.49f)
        assertEquals(150f, computeLiveWaveClipRightPx(stripWidthPx = 180f, slideOffsetPx = -30), 0f)

        // Past half cancel progress: live wave completely fades out (0f) well before cancel threshold is reached.
        assertEquals(0f, computeLiveWaveSlideAlpha(cancelProgress = 0.5f, slideOffsetPx = -60, cancelThresholdPx = 120f), 0f)
        assertEquals(0f, computeLiveWaveClipRightPx(stripWidthPx = 180f, slideOffsetPx = -220), 0f)

        // Non-finite inputs never produce NaN.
        assertTrue(computeLiveWaveSlideAlpha(Float.NaN, -20, Float.NaN).isFinite())
        assertEquals(0f, computeLiveWaveClipRightPx(Float.NaN, -20), 0f)
    }
}
