// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Root cause R2: locally recorded waveforms used to be normalised to the clip's own peak, so near-silence became a solid
 * full-height block. The scale is now absolute with a floor ([VoiceNoteSpec.QUIET_REFERENCE_AMPLITUDE]).
 */
class VoiceWaveformScaleTest {
    /** 2 s of 16 kHz PCM reduced the way `MediaRecorder.maxAmplitude` is polled: the peak magnitude of each 50 ms window. */
    private fun recorderAmplitudes(pcm: ShortArray, window: Int = 800): List<Int> =
        pcm.toList().chunked(window).map { frame -> frame.maxOf { abs(it.toInt()) } }

    private fun noise(level: Int, seed: Int): ShortArray {
        val random = Random(seed)
        return ShortArray(SAMPLES) { random.nextInt(-level, level + 1).toShort() }
    }

    private fun tone(amplitude: Double): ShortArray =
        ShortArray(SAMPLES) { index -> (amplitude * sin(2 * PI * 220.0 * index / RATE)).roundToInt().toShort() }

    /** The previous rule, kept here only as the negative control. */
    private fun peakRelative(samples: List<Int>): List<Int> {
        val peak = samples.max().toDouble()
        return samples.map { ((it / peak) * 100.0).roundToInt() }
    }

    @Test fun silentPcmStaysLowAndLoudPcmReachesTheTop() {
        val silent = VoiceNoteSpec.normalizeAmplitudes(recorderAmplitudes(noise(level = 180, seed = 7)))
        val loud = VoiceNoteSpec.normalizeAmplitudes(recorderAmplitudes(tone(amplitude = 20_000.0)))
        assertEquals(64, silent.size)
        assertEquals(64, loud.size)
        assertTrue("silent bars must stay under 15 %: ${silent.max()}", silent.max() < 15)
        assertTrue("loud bars must reach 70 %: ${loud.max()}", loud.max() >= 70)
    }

    @Test fun quietSpeechKeepsItsShapeWithoutBeingStretched() {
        // A soft voice: peaks of 2 500 over room noise of 200.
        val amplitudes = (0 until 40).map { index -> if (index in 12..26) 2_500 else 200 }
        val bars = VoiceNoteSpec.normalizeAmplitudes(amplitudes)
        assertTrue("soft speech is visible: ${bars.max()}", bars.max() in 40..69)
        assertTrue("room noise stays a dot: ${bars.first()}", bars.first() < 15)
    }

    @Test fun peakRelativeScaleWouldTurnSilenceIntoABlock() {
        // Negative control: the old rule maps the same silent clip to full-height bars, so the assertion above is
        // sensitive to the regression it guards against.
        val silent = recorderAmplitudes(noise(level = 180, seed = 7))
        assertEquals(100, peakRelative(silent).max())
        assertTrue(peakRelative(silent).count { it > 70 } > silent.size / 4)
    }

    @Test fun wireBarsKeepTheirAbsoluteScaleInTheBubble() {
        // A quiet clip from another client arrives as low 0..100 bars; the bubble must not stretch it.
        val quietWire = List(64) { if (it % 2 == 0) 4 else 6 }
        val shown = VoiceNoteSpec.sanitizeWireWaveform(quietWire, VoiceNoteSpec.DEFAULT_WAVEFORM_BARS)
        assertEquals(quietWire, shown)
        // Negative control: re-normalising wire bars to their own peak (the old bubble path) produces a full-height block.
        assertEquals(100, peakRelative(quietWire).max())
    }

    private companion object {
        const val RATE = 16_000
        const val SAMPLES = RATE * 2
    }
}
