package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.dsp.VisualizerTapProcessor
import com.droidamp.player.audio.dsp.WinampTenBandEqProcessor
import com.droidamp.player.audio.service.DroidAmpDspChain
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.domain.model.VisualizerMode
import com.droidamp.player.domain.model.WinampEqSpec
import com.droidamp.player.domain.model.formatWinampDuration
import com.droidamp.player.storage.LibraryCacheStorage
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

@OptIn(UnstableApi::class)
class AudiophileOptimizationTest {

  private fun stereoSinePcmFloatBuffer(
    sampleRateHz: Int = 44_100,
    freqHz: Float = 1_000f,
    amplitude: Float = 0.5f,
    frames: Int = 2048,
  ): ByteBuffer {
    val buf = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until frames) {
      val s = (sin(2.0 * PI * freqHz * i / sampleRateHz) * amplitude).toFloat()
      buf.putFloat(s)
      buf.putFloat(s)
    }
    buf.flip()
    return buf
  }

  @Test
  fun visualizerTapProcessor_modeAndCaptureGating_skipsUnneededWorkAndPreservesVu() {
    val processor = VisualizerTapProcessor()
    processor.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
    processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

    // VU_TRUE_PEAK skips PCM ring capture and FFT while still reporting VU + TruePeak levels.
    processor.setVisualizerConfig(mode = VisualizerMode.VU_TRUE_PEAK, capturePcm = true)
    processor.queueInput(stereoSinePcmFloatBuffer(amplitude = 0.6f))
    val vuFrame = processor.readVisualizerFrame(isPlaying = true)
    assertTrue(vuFrame.leftRmsDb > -20f)
    assertTrue(vuFrame.rightRmsDb > -20f)
    assertTrue(vuFrame.spectrumBars.all { it == 0f })
    assertTrue(vuFrame.waveform.all { it == 0f })

    // OSCILLOSCOPE skips FFT spectrum calculation while populating waveform + VU.
    processor.setVisualizerConfig(mode = VisualizerMode.OSCILLOSCOPE, capturePcm = true)
    processor.queueInput(stereoSinePcmFloatBuffer(freqHz = 440f, amplitude = 0.5f))
    val oscFrame = processor.readVisualizerFrame(isPlaying = true)
    assertTrue(oscFrame.waveform.any { it != 0f })
    assertTrue(oscFrame.spectrumBars.all { it == 0f })

    // SPECTRUM populates both spectrumBars (using cached sample-rate bin table) and waveform.
    processor.setVisualizerConfig(mode = VisualizerMode.SPECTRUM, capturePcm = true)
    processor.queueInput(stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.7f))
    val specFrame = processor.readVisualizerFrame(isPlaying = true)
    assertTrue(specFrame.spectrumBars.any { it > 0.05f })
    assertTrue(specFrame.waveform.any { it != 0f })

    // capturePcm = false keeps DSP VU alive while avoiding FFT/waveform work when deck hidden.
    processor.setVisualizerConfig(mode = VisualizerMode.SPECTRUM, capturePcm = false)
    processor.queueInput(stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.5f))
    val hiddenFrame = processor.readVisualizerFrame(isPlaying = true)
    assertTrue(hiddenFrame.leftRmsDb > -20f)
    assertEquals(0, hiddenFrame.spectrumBars.count { it > 0f })
    assertTrue(hiddenFrame.waveform.all { it == 0f })
  }

  @Test
  fun truePeakDetector_fastPath_preservesClipDetectionForInterSampleOversAndLowLevelRms() {
    val fast = TruePeakDetector().apply {
      configure(44_100)
      fullPrecisionMeteringEnabled = false
    }
    val reference = TruePeakDetector().apply {
      configure(44_100)
      fullPrecisionMeteringEnabled = true
    }

    // Quiet chunk (< FAST_PATH_CLIP_SAFE_LIMIT) exercises fast path while keeping history intact.
    val quietBuf = stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.30f, frames = 512)
    fast.processInterleavedFloat(quietBuf, 0, quietBuf.remaining(), channelCount = 2)
    reference.processInterleavedFloat(quietBuf, 0, quietBuf.remaining(), channelCount = 2)
    val quietSnap = fast.readSnapshot(isPlaying = true)
    assertTrue("Expected audible RMS on 0.30 amplitude sine", quietSnap.leftRmsDb in -15f..-12f)
    assertFalse("Quiet signal must not latch clip", quietSnap.clippedSticky)

    // Inter-sample over chunk (0.85 peak < 1.0 raw PCM, yet 0.85*sqrt(2)=1.202 > 1.0 between samples).
    val frames = 256
    val overBuf = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until frames) {
      val s = if (i % 4 < 2) 0.85f else -0.85f
      overBuf.putFloat(s)
      overBuf.putFloat(0.2f)
    }
    overBuf.flip()
    fast.processInterleavedFloat(overBuf, 0, overBuf.remaining(), channelCount = 2)
    reference.processInterleavedFloat(overBuf, 0, overBuf.remaining(), channelCount = 2)

    val overSnap = fast.readSnapshot(isPlaying = true)
    assertTrue("Fast path must fall back and latch sticky CLIP on inter-sample over", overSnap.clippedSticky)
    assertEquals(reference.maxObservedTruePeakLinear(), fast.maxObservedTruePeakLinear(), 1e-5f)
  }

  @Test
  fun winampEqAndParametricEq_steadyStateFastLoop_matchesActiveBandsAndRampsSmoothly() {
    val geq = WinampTenBandEqProcessor()
    geq.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
    val geqBands = MutableList(WinampEqSpec.BAND_COUNT) { 0f }.apply { this[4] = 6.0f } // 1 kHz +6 dB
    geq.updateEqualizerState(EqualizerState(enabled = true, preampDb = 0f, bandsDb = geqBands))
    geq.flush(AudioProcessor.StreamMetadata.DEFAULT)

    // Chunk 1: steady-state fast loop with 1 active band out of 10
    val in1 = stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.25f, frames = 1024)
    geq.queueInput(in1)
    val out1 = geq.output
    var maxAbs1 = 0f
    while (out1.hasRemaining()) {
      val v = abs(out1.getFloat())
      assertTrue(v.isFinite())
      if (v > maxAbs1) maxAbs1 = v
    }
    assertTrue("1kHz +6dB steady loop must boost > 0.40, got $maxAbs1", maxAbs1 > 0.40f)

    // Chunk 2: change bands to ramp -> steady loop seamlessly
    val geqBands2 = MutableList(WinampEqSpec.BAND_COUNT) { 0f }.apply { this[4] = -6.0f }
    geq.updateEqualizerState(EqualizerState(enabled = true, preampDb = 0f, bandsDb = geqBands2))
    geq.queueInput(stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.25f, frames = 2048))
    val out2 = geq.output
    var tailMax = 0f
    val totalFloats = out2.remaining() / 4
    for (i in 0 until totalFloats) {
      val v = abs(out2.getFloat())
      assertTrue(v.isFinite())
      if (i > totalFloats - 256 && v > tailMax) tailMax = v
    }
    assertTrue("After ramp to -6dB, tail peak must attenuate < 0.20, got $tailMax", tailMax < 0.20f)

    // PEQ: 4 bands -> shrink to 1 band mid-stream
    val peq = ParametricEqProcessor()
    peq.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
    peq.updateState(
      ParametricEqState(
        enabled = true,
        bands =
          listOf(
            PeqBand(frequencyHz = 1_000.0, gainDb = 6.0f, q = 1.4, enabled = true),
            PeqBand(frequencyHz = 4_000.0, gainDb = 0.0f, q = 1.0, enabled = false),
            PeqBand(frequencyHz = 8_000.0, gainDb = 3.0f, q = 1.0, enabled = true),
          ),
      ),
    )
    peq.flush(AudioProcessor.StreamMetadata.DEFAULT)
    peq.queueInput(stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.25f, frames = 1024))
    val pOut1 = peq.output
    var pMax1 = 0f
    while (pOut1.hasRemaining()) {
      val v = abs(pOut1.getFloat())
      assertTrue(v.isFinite())
      if (v > pMax1) pMax1 = v
    }
    assertTrue("PEQ +6dB steady loop must boost > 0.40, got $pMax1", pMax1 > 0.40f)

    // Shrink active band count while ramping tail band smoothly back to unity
    peq.updateState(
      ParametricEqState(
        enabled = true,
        bands = listOf(PeqBand(frequencyHz = 1_000.0, gainDb = -6.0f, q = 1.4, enabled = true)),
      ),
    )
    peq.queueInput(stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.25f, frames = 2048))
    val pOut2 = peq.output
    var pTailMax = 0f
    val pCount = pOut2.remaining() / 4
    for (i in 0 until pCount) {
      val v = abs(pOut2.getFloat())
      assertTrue(v.isFinite())
      if (i > pCount - 256 && v > pTailMax) pTailMax = v
    }
    assertTrue("PEQ shrink + cut tail must attenuate < 0.20, got $pTailMax", pTailMax < 0.20f)
  }

  @Test
  fun loudnessCacheAndCoordinator_batchedDeferredWrites_flushesEvery16AndOnCompletion() = runTest {
    val countingStorage = object : LibraryCacheStorage {
      private val data = HashMap<String, String>()
      var writeCount = 0
      override fun readText(key: String): String? = data[key]
      override fun writeText(key: String, content: String) {
        writeCount++
        data[key] = content
      }
      override fun delete(key: String) {
        data.remove(key)
      }
    }

    val cache = LoudnessMetadataCache(countingStorage)
    val dispatcher = StandardTestDispatcher(testScheduler)
    val scanner = object : PcmTrackLoudnessScanner {
      override suspend fun scanTrack(track: AudioTrack): LoudnessScanOutcome =
        LoudnessScanOutcome.Success(
          EbuR128Analyzer.LoudnessResult(
            integratedLufs = -14.0,
            replayGainDb = -4.0f,
            truePeakLinear = 0.9f,
            truePeakDb = -0.91f,
            sampleRateHz = 44_100,
            totalFrames = 44_100L,
            subBlockEnergies = DoubleArray(8) { 0.01 },
          ),
        )
    }

    val tracks = (0 until 20).map { i ->
      AudioTrack(
        id = "opt-$i",
        uriString = "file:///music/opt_$i.flac",
        title = "Track $i",
        artist = "Artist",
        album = "Album",
        fileName = "opt_$i.flac",
        folderPath = "/music",
        durationMs = 180_000L,
      )
    }

    val coordinator = LoudnessScanCoordinator(this, scanner, cache, ioDispatcher = dispatcher)
    coordinator.onQueueUpdated(
      queueTracks = tracks,
      currentIndex = 0,
      replayGainMode = ReplayGainMode.TRACK,
      smartQueueScanEnabled = true,
    )
    testScheduler.advanceUntilIdle()

    // 20 tracks with FLUSH_BATCH_SIZE = 16 -> exactly 2 disk writes (at 16 + final flush in finally)
    assertEquals(2, countingStorage.writeCount)
    assertEquals(20, cache.cachedCount.value)

    // Verify all 20 tracks survived to storage when reloaded by a fresh cache instance
    val reloaded = LoudnessMetadataCache(countingStorage)
    reloaded.ensureLoaded()
    assertEquals(20, reloaded.cachedCount.value)
    assertNotNull(reloaded.get(tracks.last().uriString, tracks.last().durationMs))
  }

  @Test
  fun ebuR128Session_primitiveBuffersAndPcm16Reuse_matchesFloatReference() {
    val sampleRate = 48_000
    val totalFrames = sampleRate * 2 // 2 seconds -> 20 hop sub-blocks
    val floatInterleaved = FloatArray(totalFrames * 2)
    val pcm16Interleaved = ShortArray(totalFrames * 2)
    for (i in 0 until totalFrames) {
      val s = (sin(2.0 * PI * 997.0 * i / sampleRate) * 0.5).toFloat()
      floatInterleaved[i * 2] = s
      floatInterleaved[i * 2 + 1] = s
      val q = (s * 32768f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
      pcm16Interleaved[i * 2] = q
      pcm16Interleaved[i * 2 + 1] = q
    }

    val floatRef = EbuR128Analyzer.analyzePcmFloat(floatInterleaved, totalFrames, sampleRate, 2)!!
    val pcm16Session = EbuR128Session(sampleRate, 2)
    // Feed in varying chunk sizes so internal pcm16FloatScratch resizes and reuses cleanly
    val chunkFrames1 = 1024
    val chunk1 = pcm16Interleaved.copyOfRange(0, chunkFrames1 * 2)
    val chunk2 = pcm16Interleaved.copyOfRange(chunkFrames1 * 2, pcm16Interleaved.size)
    pcm16Session.processPcm16(chunk1, chunkFrames1)
    pcm16Session.processPcm16(chunk2, totalFrames - chunkFrames1)
    val pcm16Result = pcm16Session.finish()!!

    assertEquals(floatRef.integratedLufs, pcm16Result.integratedLufs, 0.05)
    assertEquals(floatRef.truePeakLinear, pcm16Result.truePeakLinear, 0.002f)

    val album = EbuR128Analyzer.computeAlbumLoudness(listOf(floatRef, pcm16Result))
    assertNotNull(album)
    assertEquals(floatRef.integratedLufs, album!!.integratedLufs, 0.05)
  }

  @Test
  fun formatWinampDuration_andSampleRateDisplay_zeroRegexFormattingMatchesExactSpec() {
    assertEquals("00:00", formatWinampDuration(-500L))
    assertEquals("00:00", formatWinampDuration(0L))
    assertEquals("00:09", formatWinampDuration(9_000L))
    assertEquals("01:05", formatWinampDuration(65_000L))
    assertEquals("100:05", formatWinampDuration(6_005_000L))

    fun trackWithSr(sr: Int) = AudioTrack(
      id = "sr-$sr",
      uriString = "file:///music/$sr.flac",
      title = "T",
      artist = "A",
      fileName = "$sr.flac",
      folderPath = "/music",
      durationMs = 1_000L,
      sampleRateHz = sr,
    )
    assertEquals("44.1", trackWithSr(44_100).sampleRateKhzDisplay)
    assertEquals("48", trackWithSr(48_000).sampleRateKhzDisplay)
    assertEquals("96", trackWithSr(96_000).sampleRateKhzDisplay)
    assertEquals("176.4", trackWithSr(176_400).sampleRateKhzDisplay)
    assertEquals("--", trackWithSr(0).sampleRateKhzDisplay)
  }

  @Test
  fun droidAmpDspChain_oldChainResetDoesNotAffectFreshRebuiltChain() {
    val oldChain = DroidAmpDspChain()
    oldChain.visualizerTapProcessor.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
    oldChain.visualizerTapProcessor.flush(AudioProcessor.StreamMetadata.DEFAULT)

    val freshChain = DroidAmpDspChain().apply {
      setVisualizerConfig(VisualizerMode.SPECTRUM, capturePcm = true)
    }
    freshChain.visualizerTapProcessor.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
    freshChain.visualizerTapProcessor.flush(AudioProcessor.StreamMetadata.DEFAULT)

    // Simulate async oldPlayer.release() resetting old DSP chain
    oldChain.visualizerTapProcessor.reset()

    freshChain.visualizerTapProcessor.queueInput(stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.7f))
    val frame = freshChain.readVisualizerFrame(isPlaying = true)
    assertTrue("Fresh rebuilt chain must emit live spectrum bars after old chain reset", frame.spectrumBars.any { it > 0.05f })
  }
}
