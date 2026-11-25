package com.droidamp.player.audio.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class BiquadFilterExpandedTest {

  @Test
  fun vicanekHighFreqPeaking_avoidsNyquistCrushAndMatchesCenterGain() {
    val sr = 44_100
    val fc = 16_000.0
    val boost = BiquadFilter.peakingEq(sr, fc, gainDb = 12f, q = 1.4142135623730951, maxGainDb = 24f)
    assertFalse(boost.isBypassed)

    // Center gain must hit exact +12 dB (0 dB at DC)
    assertEquals(0.0, BiquadFilter.magnitudeDbAt(boost, 20.0, sr), 0.02)
    assertEquals(12.0, BiquadFilter.magnitudeDbAt(boost, fc, sr), 0.1)
    // Near Nyquist (21 kHz), matched-Z avoids crushing below 0 dB like classic bilinear RBJ
    assertTrue(BiquadFilter.magnitudeDbAt(boost, 20_500.0, sr) > 1.0)

    // Verify cut symmetry at 16 kHz (-9 dB)
    val cut = BiquadFilter.peakingEq(sr, fc, gainDb = -9f, q = 1.414, maxGainDb = 24f)
    assertEquals(-9.0, BiquadFilter.magnitudeDbAt(cut, fc, sr), 0.1)
  }

  @Test
  fun shelvesPassFiltersNotchAndAllPass_matchAnalyticalMagnitudeResponses() {
    val sr = 48_000

    // Low shelf +6 dB @ 120 Hz -> ~+6 dB at 20 Hz, 0 dB at 10 kHz
    val ls = BiquadFilter.lowShelf(sr, 120.0, gainDb = 6f, q = 0.707)
    assertEquals(6.0, BiquadFilter.magnitudeDbAt(ls, 20.0, sr), 0.15)
    assertEquals(3.0, BiquadFilter.magnitudeDbAt(ls, 120.0, sr), 0.2)
    assertEquals(0.0, BiquadFilter.magnitudeDbAt(ls, 10_000.0, sr), 0.05)

    // High shelf -8 dB @ 4000 Hz -> ~0 dB at 100 Hz, ~-8 dB at 18 kHz
    val hs = BiquadFilter.highShelf(sr, 4000.0, gainDb = -8f, q = 0.707)
    assertEquals(0.0, BiquadFilter.magnitudeDbAt(hs, 100.0, sr), 0.05)
    assertEquals(-8.0, BiquadFilter.magnitudeDbAt(hs, 18_000.0, sr), 0.25)

    // Low pass 1 kHz -> 0 dB @ 50 Hz, -3 dB @ 1 kHz, strongly attenuated @ 10 kHz
    val lp = BiquadFilter.lowPass(sr, 1000.0, q = 0.70710678)
    assertEquals(0.0, BiquadFilter.magnitudeDbAt(lp, 50.0, sr), 0.05)
    assertEquals(-3.01, BiquadFilter.magnitudeDbAt(lp, 1000.0, sr), 0.1)
    assertTrue(BiquadFilter.magnitudeDbAt(lp, 10_000.0, sr) < -36.0)

    // High pass 1 kHz -> strongly attenuated @ 50 Hz, -3 dB @ 1 kHz, ~0 dB @ 10 kHz
    val hp = BiquadFilter.highPass(sr, 1000.0, q = 0.70710678)
    assertTrue(BiquadFilter.magnitudeDbAt(hp, 50.0, sr) < -40.0)
    assertEquals(-3.01, BiquadFilter.magnitudeDbAt(hp, 1000.0, sr), 0.1)
    assertEquals(0.0, BiquadFilter.magnitudeDbAt(hp, 10_000.0, sr), 0.05)

    // Notch @ 2 kHz -> deep notch at 2 kHz, ~0 dB out-of-band
    val notch = BiquadFilter.notch(sr, 2000.0, q = 5.0)
    assertTrue(BiquadFilter.magnitudeDbAt(notch, 2000.0, sr) < -40.0)
    assertEquals(0.0, BiquadFilter.magnitudeDbAt(notch, 200.0, sr), 0.05)
    assertEquals(0.0, BiquadFilter.magnitudeDbAt(notch, 12_000.0, sr), 0.05)

    // All-pass preserves flat 0 dB magnitude across spectrum AND through live sample filter
    val ap = BiquadFilter.allPass(sr, 1500.0, q = 1.2)
    for (f in listOf(30.0, 440.0, 1500.0, 8000.0, 18000.0)) {
      assertEquals(0.0, BiquadFilter.magnitudeDbAt(ap, f, sr), 1e-6)
    }
    val st = BiquadState()
    var inSq = 0.0
    var outSq = 0.0
    for (n in 0 until 8192) {
      val x = sin(2.0 * PI * 1500.0 * n / sr)
      val y = st.process(x, ap)
      if (n >= 2000) {
        inSq += x * x
        outSq += y * y
      }
    }
    assertEquals(1.0, sqrt(outSq / inSq), 0.02)
  }
}
