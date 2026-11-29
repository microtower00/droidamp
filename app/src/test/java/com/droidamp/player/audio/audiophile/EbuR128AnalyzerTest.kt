package com.droidamp.player.audio.audiophile

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EbuR128AnalyzerTest {

  @Test
  fun halvingAmplitudeShiftsIntegratedLufsAndReplayGain2ByExactSixDecibels() {
    val sampleRate = 48_000
    val frames = sampleRate * 4
    val loud = stereoSine(sampleRate, 997.0, frames, amplitude = 0.5f)
    val quiet = stereoSine(sampleRate, 997.0, frames, amplitude = 0.25f)

    val loudResult = EbuR128Analyzer.analyzePcmFloat(loud, frames, sampleRate, 2)
    val quietResult = EbuR128Analyzer.analyzePcmFloat(quiet, frames, sampleRate, 2)

    assertNotNull(loudResult)
    assertNotNull(quietResult)
    val lufsDiff = loudResult!!.integratedLufs - quietResult!!.integratedLufs
    assertEquals(6.02, lufsDiff, 0.08)

    // ReplayGain 2.0 target is -18.0 LUFS.
    assertEquals((-18.0 - loudResult.integratedLufs).toFloat(), loudResult.replayGainDb, 1e-4f)
    assertEquals((-18.0 - quietResult.integratedLufs).toFloat(), quietResult.replayGainDb, 1e-4f)
    assertEquals(-6.02f, loudResult.replayGainDb - quietResult.replayGainDb, 0.08f)
  }

  @Test
  fun kWeightingMatchesAcross44100And48000And96000Hz() {
    val durationSec = 4
    val res441 = analyzeSineAtSampleRate(44_100, durationSec, 997.0, 0.2f)
    val res480 = analyzeSineAtSampleRate(48_000, durationSec, 997.0, 0.2f)
    val res960 = analyzeSineAtSampleRate(96_000, durationSec, 997.0, 0.2f)

    assertEquals(res480.integratedLufs, res441.integratedLufs, 0.15)
    assertEquals(res480.integratedLufs, res960.integratedLufs, 0.15)
  }

  @Test
  fun absoluteAndRelativeGatingIgnoreSilenceAndVeryQuietPassages() {
    val sampleRate = 48_000
    val segmentFrames = sampleRate * 2 // 2s each
    val samples = FloatArray(segmentFrames * 3 * 2)

    // Segment 1: -75 LUFS near-silence -> rejected by -70 LUFS absolute gate
    for (f in 0 until segmentFrames) {
      val s = (1.8e-4 * sin(2.0 * PI * 997.0 * f / sampleRate)).toFloat()
      samples[f * 2] = s
      samples[f * 2 + 1] = s
    }
    // Segment 2: -14 LUFS loud passage (~0.20 amplitude stereo)
    for (f in 0 until segmentFrames) {
      val idx = segmentFrames + f
      val s = (0.20 * sin(2.0 * PI * 997.0 * f / sampleRate)).toFloat()
      samples[idx * 2] = s
      samples[idx * 2 + 1] = s
    }
    // Segment 3: -30 LUFS quiet passage -> rejected by -10 LU relative gate
    for (f in 0 until segmentFrames) {
      val idx = segmentFrames * 2 + f
      val s = (0.03 * sin(2.0 * PI * 997.0 * f / sampleRate)).toFloat()
      samples[idx * 2] = s
      samples[idx * 2 + 1] = s
    }

    val gatedResult = EbuR128Analyzer.analyzePcmFloat(samples, segmentFrames * 3, sampleRate, 2)!!
    val foregroundOnly = analyzeSineAtSampleRate(sampleRate, 2, 997.0, 0.20f)

    // Transitions between segments contribute at most a tiny edge effect.
    assertEquals(foregroundOnly.integratedLufs, gatedResult.integratedLufs, 0.6)
  }

  @Test
  fun albumLoudnessCombinesTrackSubBlocksIntoAccuratePowerAverage() {
    val sampleRate = 48_000
    val trackA = analyzeSineAtSampleRate(sampleRate, 3, 997.0, 0.4f) // louder by ~12 dB
    val trackB = analyzeSineAtSampleRate(sampleRate, 3, 997.0, 0.1f)

    val album = EbuR128Analyzer.computeAlbumLoudness(listOf(trackA, trackB))
    assertNotNull(album)

    val linearMean = (trackA.integratedLufs + trackB.integratedLufs) / 2.0
    assertTrue(
      "Expected album power-gated average (${album!!.integratedLufs}) to weight louder track above arithmetic mean ($linearMean)",
      album.integratedLufs > linearMean + 1.5,
    )
    assertEquals((-18.0 - album.integratedLufs).toFloat(), album.albumGainDb, 1e-4f)
    assertEquals(trackA.truePeakLinear, album.albumTruePeakLinear, 1e-4f)
  }

  @Test
  fun pureDigitalSilenceReturnsNull() {
    val silent = FloatArray(48_000 * 2)
    assertNull(EbuR128Analyzer.analyzePcmFloat(silent, 48_000, 48_000, 2))
  }

  @Test
  fun measuresOversampledTruePeakAboveUnityOnPhaseShiftedSine() {
    val frames = 1_024
    val samples = FloatArray(frames * 2)
    for (f in 0 until frames) {
      // Phase-shifted fs/4 wave with 0.95 sample peaks (amplitude ~1.3435) produces +2.5 dBTP inter-sample peak.
      val s = (1.3435 * sin(2.0 * PI * 0.25 * f + PI / 4.0)).toFloat()
      samples[f * 2] = s
      samples[f * 2 + 1] = s
    }
    val res = EbuR128Analyzer.analyzePcmFloat(samples, frames, 48_000, 2)!!
    assertTrue("Expected truePeakLinear > 1.2 on fs/4 rotated wave, got ${res.truePeakLinear}", res.truePeakLinear > 1.2f)
    val expectedDb = (20.0 * log10(res.truePeakLinear.toDouble())).toFloat()
    assertTrue(abs(res.truePeakDb - expectedDb) < 0.05f)
  }

  private fun analyzeSineAtSampleRate(
    sampleRateHz: Int,
    durationSec: Int,
    freqHz: Double,
    amplitude: Float,
  ): EbuR128Analyzer.LoudnessResult {
    val frames = sampleRateHz * durationSec
    return EbuR128Analyzer.analyzePcmFloat(
      stereoSine(sampleRateHz, freqHz, frames, amplitude),
      frames,
      sampleRateHz,
      2,
    )!!
  }

  private fun stereoSine(
    sampleRateHz: Int,
    freqHz: Double,
    frames: Int,
    amplitude: Float,
  ): FloatArray {
    val out = FloatArray(frames * 2)
    for (f in 0 until frames) {
      val s = (amplitude * sin(2.0 * PI * freqHz * f / sampleRateHz)).toFloat()
      out[f * 2] = s
      out[f * 2 + 1] = s
    }
    return out
  }
}
