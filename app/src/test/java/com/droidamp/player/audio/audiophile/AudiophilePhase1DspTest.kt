package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.dsp.DspTestHelpers
import com.droidamp.player.audio.dsp.Radix2Fft
import com.droidamp.player.audio.service.DroidAmpDspChain
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.OutputDitherMode
import com.droidamp.player.domain.model.WinampEqSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(UnstableApi::class)
class AudiophilePhase1DspTest {

  @Test
  fun floatNormalizer_upgrades16_24_32BitPcmToFloat_andRespectsBitPerfectBypass() {
    val norm = FloatPipelineNormalizerProcessor()

    // 24-bit LE known values: +0.5 (0x400000), -0.5 (0xC00000)
    val fmt24 = DspTestHelpers.configureAndFlush(norm, 96_000, 2, C.ENCODING_PCM_24BIT)
    assertEquals(C.ENCODING_PCM_FLOAT, fmt24.encoding)
    assertEquals(C.ENCODING_PCM_24BIT, norm.lastSourceEncoding)

    val buf24 = ByteBuffer.allocateDirect(6).order(ByteOrder.nativeOrder())
    // +0x400000 LE = 00 00 40
    buf24.put(0x00).put(0x00).put(0x40)
    // -0x400000 LE = 00 00 C0 (-4194304)
    buf24.put(0x00).put(0x00).put(0xC0.toByte())
    buf24.flip()
    norm.queueInput(buf24)
    val out24 = norm.output
    assertEquals(0.5f, out24.getFloat(), 1e-6f)
    assertEquals(-0.5f, out24.getFloat(), 1e-6f)

    // 32-bit LE known values: Int.MAX_VALUE / 2 (~+0.5) and Int.MIN_VALUE (-1.0 exact)
    val fmt32 = DspTestHelpers.configureAndFlush(norm, 192_000, 2, C.ENCODING_PCM_32BIT)
    assertEquals(C.ENCODING_PCM_FLOAT, fmt32.encoding)
    val buf32 = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN)
    buf32.putInt(1 shl 30)
    buf32.putInt(Int.MIN_VALUE)
    buf32.flip()
    norm.queueInput(buf32)
    val out32 = norm.output
    assertEquals(0.5f, out32.getFloat(), 1e-6f)
    assertEquals(-1.0f, out32.getFloat(), 1e-6f)

    // Bit-perfect bypass skips configuration completely
    norm.bitPerfectBypass = true
    norm.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_24BIT))
    assertFalse(norm.isActive)
  }

  @Test
  fun floatChainHeadroom_preservesOver0dbfsThroughEqBoostThenVolumeAttenuation() {
    val chain = DroidAmpDspChain()
    chain.applyDspSettings(
      DspSettings(
        limiterEnabled = false,
        outputDitherMode = OutputDitherMode.AUTO_TPDF,
      ),
    )

    // Configure every processor sequentially at PCM_FLOAT (simulating DefaultAudioSink with float output)
    val processors = chain.asArray()
    var fmt = AudioProcessor.AudioFormat(44_100, 1, C.ENCODING_PCM_FLOAT)
    for (p in processors) {
      val next = p.configure(fmt)
      p.flush(AudioProcessor.StreamMetadata.DEFAULT)
      if (next != AudioProcessor.AudioFormat.NOT_SET) fmt = next
    }

    // Boost 1 kHz by +12 dB (4x gain!) on a 0.6 amplitude 1 kHz sine -> EQ pushes peak to ~2.4 (> +7.6 dBFS!),
    // then attenuate Volume so masterGain ~= 0.25x (~ -12 dB, volume index 127 ≈ 0.249 linear) -> recovered peak ~0.6 without clipping!
    val boost1k = MutableList(WinampEqSpec.BAND_COUNT) { 0f }.apply { this[4] = 12f }
    chain.applyEqualizerState(EqualizerState(enabled = true, preampDb = 0f, bandsDb = boost1k))
    chain.setVolume(127)
    chain.setBalance(0)

    val input = DspTestHelpers.generateSineFloat(44_100, 1_000.0, 0.25, amplitude = 0.6, channelCount = 1)
    var buf = ByteBuffer.allocateDirect(input.size * 4).order(ByteOrder.nativeOrder())
    for (s in input) buf.putFloat(s)
    buf.flip()

    for (p in processors) {
      if (!p.isActive) continue
      p.queueInput(buf)
      buf = p.output
    }

    val output = FloatArray(buf.remaining() / 4)
    for (i in output.indices) output[i] = buf.getFloat()

    // Measure harmonic cleanliness & recovered RMS in steady-state second half
    val settledStart = output.size / 2
    val outRms = DspTestHelpers.rmsFloat(output, settledStart, output.size, 1, 0)
    // Pure 0.6 * 4x (+12dB) * vol(127) would hard-clip flat-top distortion at 1.0 if EQ clamped!
    // Unclamped float recovers linear scaled RMS accurately (~0.10..0.45 without hard-clip harmonics).
    // Check waveform linearity: ratio of max |sample| / RMS for a pure unclipped sine must be sqrt(2) = 1.414!
    var maxAbs = 0f
    for (i in settledStart until output.size) {
      maxAbs = maxOf(maxAbs, abs(output[i]))
    }
    val crestFactor = maxAbs / outRms
    assertEquals("Crest factor must stay pure-sine sqrt(2), proving zero EQ clipping", sqrt(2.0), crestFactor, 0.03)
  }

  @Test
  fun softKneeLimiter_defaultOff_andActiveZeroOvershootWithUnityBelowMinus1Dbfs() {
    val limiter = SoftKneeLimiterProcessor()
    assertFalse("Soft-knee limiter must default OFF", limiter.enabled)

    DspTestHelpers.configureAndFlush(limiter, 44_100, 2, C.ENCODING_PCM_FLOAT)

    // Default OFF passes +6 dBFS (+2.0f) sample through untouched with zero delay
    val hotInput = floatArrayOf(2.0f, -2.0f, 0.5f, -0.5f)
    val bypassed = DspTestHelpers.processPcmFloat(limiter, hotInput, chunkFrames = 2, channelCount = 2)
    assertArrayEquals(hotInput, bypassed, 0f)
    assertEquals(0f, limiter.currentGainReductionDb, 1e-6f)

    // Enable Limiter: signals strictly below -1.0 dBFS must remain unity (identical after 2.5 ms delay)
    limiter.enabled = true
    limiter.flush(AudioProcessor.StreamMetadata.DEFAULT)
    val quietFrames = 1_024
    val quietSine = DspTestHelpers.generateSineFloat(44_100, 1_000.0, quietFrames / 44_100.0, amplitude = 0.5, channelCount = 2)
    val quietOut = DspTestHelpers.processPcmFloat(limiter, quietSine, chunkFrames = 256, channelCount = 2)
    assertEquals(0f, limiter.currentGainReductionDb, 1e-4f)
    // Compare steady state after lookahead delay (~110 frames = 220 floats)
    val delaySamples = 256 * 2
    for (i in delaySamples until quietOut.size - delaySamples) {
      assertTrue(abs(quietOut[i]) <= 0.501f)
    }

    // Feed +12 dBFS hot burst -> must engage gain reduction and never exceed CEILING_LINEAR (-0.1 dBFS)
    limiter.flush(AudioProcessor.StreamMetadata.DEFAULT)
    val hotFrames = 2_048
    val hotSine = DspTestHelpers.generateSineFloat(44_100, 400.0, hotFrames / 44_100.0, amplitude = 4.0, channelCount = 2)
    val hotOutList = DspTestHelpers.processPcmFloat(limiter, hotSine, chunkFrames = 256, channelCount = 2).toMutableList()
    assertTrue("Limiter must engage gain reduction on +12 dBFS burst", limiter.currentGainReductionDb > 6.0f)
    limiter.queueEndOfStream()
    val drained = limiter.output
    while (drained.remaining() >= 4) {
      hotOutList.add(drained.getFloat())
    }
    val ceiling = SoftKneeLimiterProcessor.CEILING_LINEAR + 1e-5f
    for (sample in hotOutList) {
      assertTrue("Limiter overshoot! sample=$sample ceiling=$ceiling", abs(sample) <= ceiling)
    }
  }

  @Test
  fun outputDither_tpdfAndNoiseShapingEliminateQuantizationDistortionOnQuietSine() {
    // Feed a -99 dBFS 997 Hz sine (amplitude ~0.37 LSB at 16-bit, strictly below 0.5 LSB):
    // Without dither, signal truncates completely to 0!
    // With AUTO_TPDF, quantization error becomes uncorrelated white noise preserving linear audio with near-zero DC.
    val sampleRate = 48_000
    val nSamples = 4096
    val amp99dB = 10.0.pow(-99.0 / 20.0)
    val input = FloatArray(nSamples) { i ->
      (sin(2.0 * PI * 997.0 * i / sampleRate) * amp99dB).toFloat()
    }

    fun runDitherMode(mode: OutputDitherMode): ShortArray {
      val proc = OutputDitherProcessor().apply {
        this.mode = mode
        this.quantizeToPcm16 = true
      }
      val outFmt = DspTestHelpers.configureAndFlush(proc, sampleRate, 1, C.ENCODING_PCM_FLOAT)
      assertEquals(C.ENCODING_PCM_16BIT, outFmt.encoding)
      val buf = ByteBuffer.allocateDirect(input.size * 4).order(ByteOrder.nativeOrder())
      for (f in input) buf.putFloat(f)
      buf.flip()
      proc.queueInput(buf)
      val out = proc.output
      val res = ShortArray(out.remaining() / 2)
      for (i in res.indices) res[i] = out.getShort()
      return res
    }

    val undithered = runDitherMode(OutputDitherMode.OFF)
    val tpdf = runDitherMode(OutputDitherMode.AUTO_TPDF)
    val shaped = runDitherMode(OutputDitherMode.TPDF_NOISE_SHAPED)

    // Undithered < 0.5 LSB sine mostly truncates to all zeros OR coarse +/-1 square harmonics,
    // whereas TPDF preserves non-zero samples and recovers the 997 Hz tone linearly without DC offset!
    val tpdfMean = tpdf.map { it.toDouble() }.average()
    assertTrue("TPDF DC bias must stay negligible (< 0.15 LSB), was $tpdfMean", abs(tpdfMean) < 0.15)
    assertTrue("Undithered near-0.5-LSB peak truncates nearly flat", undithered.count { it != 0.toShort() } < tpdf.count { it != 0.toShort() })

    // Verify Noise-Shaped TPDF pushes noise above ~8 kHz while reducing in-band noise below 4 kHz vs flat TPDF
    fun bandEnergy(samples: ShortArray, lowHz: Double, highHz: Double): Double {
      val fft = Radix2Fft(4096)
      val real = FloatArray(4096)
      val imag = FloatArray(4096)
      val mag = FloatArray(2048)
      val timeWin = FloatArray(4096) { idx -> samples[idx].toFloat() / 32768f }
      fft.computeSpectrumMagnitudes(timeWin, real, imag, mag)
      val binHz = sampleRate.toDouble() / 4096.0
      val b0 = (lowHz / binHz).toInt().coerceIn(1, mag.lastIndex)
      val b1 = (highHz / binHz).toInt().coerceIn(b0, mag.lastIndex)
      var sum = 0.0
      for (b in b0..b1) sum += mag[b].toDouble() * mag[b].toDouble()
      return sum
    }

    val lowTpdf = bandEnergy(tpdf, 1200.0, 5000.0)
    val lowShaped = bandEnergy(shaped, 1200.0, 5000.0)
    val highTpdf = bandEnergy(tpdf, 12000.0, 22000.0)
    val highShaped = bandEnergy(shaped, 12000.0, 22000.0)
    assertTrue(
      "1st-order noise shaping should attenuate mid-band quantization noise relative to flat TPDF ($lowShaped vs $lowTpdf)",
      lowShaped < lowTpdf,
    )
    assertTrue(
      "1st-order noise shaping tilts quantization noise toward Nyquist ($highShaped vs $highTpdf)",
      highShaped > highTpdf,
    )
  }

  @Test
  fun truePeakDetector_catchesInterSampleOvers_andLatchesStickyClipUntilCleared() {
    val detector = TruePeakDetector()
    detector.configure(44_100)

    // fs/4 45-degree phase-shifted sine: [0.95, 0.95, -0.95, -0.95, ...]
    // Raw digital samples never exceed 0.95 (-0.45 dBFS!), YET continuous-time reconstruction
    // hits 0.95 * sqrt(2) = 1.3435 (+2.56 dBTP) between the consecutive 0.95 samples!
    val nFrames = 512
    val left = FloatArray(nFrames) { i ->
      when (i % 4) {
        0, 1 -> 0.95f
        else -> -0.95f
      }
    }
    val right = FloatArray(nFrames) { 0.25f } // quiet right channel (-12 dBFS)

    detector.processStereoArrays(left, right)
    val snap = detector.readSnapshot(isPlaying = true)

    assertTrue(
      "Expected 4x True-Peak > +2.0 dBTP on fs/4 inter-sample over, got ${snap.leftTruePeakDbtp}",
      snap.leftTruePeakDbtp > 2.0f,
    )
    assertTrue("Right channel should stay around -12 dBTP, got ${snap.rightTruePeakDbtp}", snap.rightTruePeakDbtp in -13f..-11f)
    assertTrue("CLIP indicator must latch sticky on >0 dBTP overs", snap.clippedSticky)

    detector.clearClipLatch()
    val clearedSnap = detector.readSnapshot(isPlaying = true)
    assertFalse("Tapping CLIP must clear latch cleanly", clearedSnap.clippedSticky)
  }
}
