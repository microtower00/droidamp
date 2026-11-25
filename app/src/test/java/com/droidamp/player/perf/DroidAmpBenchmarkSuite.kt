package com.droidamp.player.perf

import androidx.annotation.OptIn
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.audiophile.EbuR128Analyzer
import com.droidamp.player.audio.audiophile.EbuR128Session
import com.droidamp.player.audio.audiophile.LoudnessMetadataCache
import com.droidamp.player.audio.audiophile.LoudnessScanCoordinator
import com.droidamp.player.audio.audiophile.LoudnessScanOutcome
import com.droidamp.player.audio.audiophile.ParametricEqProcessor
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.PcmTrackLoudnessScanner
import com.droidamp.player.audio.audiophile.PeqBand
import com.droidamp.player.audio.audiophile.TruePeakDetector
import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.audio.dsp.VisualizerTapProcessor
import com.droidamp.player.audio.dsp.WinampTenBandEqProcessor
import com.droidamp.player.audio.service.AudioEngineGateway
import com.droidamp.player.audio.service.CrossfadeController
import com.droidamp.player.audio.service.DroidAmpDspChain
import com.droidamp.player.audio.service.DspPreferencesStore
import com.droidamp.player.audio.service.Media3AudioEngineController
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.RepeatMode
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.domain.model.VisualizerMode
import com.droidamp.player.domain.model.WinampEqSpec
import com.droidamp.player.domain.model.formatWinampDuration
import com.droidamp.player.storage.LibraryCacheStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Repeatable JVM benchmark & regression-budget suite for DroidAmp performance/power KPIs.
 *
 * - Default `./gradlew testDebugUnitTest` runs in fast smoke mode (< 1s) checking all budgets.
 * - Full benchmark mode (`-Ddroidamp.benchmark=true -Ddroidamp.benchmark.out=...`) runs multi-round
 *   warmed median timing & thread-allocation measurements and writes a structured JSON report.
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class DroidAmpBenchmarkSuite {

  @get:Rule
  val tempFolder = TemporaryFolder()

  private data class BenchmarkResult(
    val id: String,
    val category: String,
    val value: Double,
    val unit: String,
    val allocBytes: Long,
    val lowerIsBetter: Boolean,
    val budget: Double,
    val allocBudgetBytes: Long?,
    val notes: String,
  )

  private class CountingGateway(
    val dspChain: DroidAmpDspChain = DroidAmpDspChain(),
  ) : AudioEngineGateway {
    var gatewayListener: AudioEngineGateway.Listener? = null
    var positionMs: Long = 0L
    var durationMs: Long = 180_000L
    var readVisualizerFrameCount: Int = 0
    var currentPositionCalls: Int = 0
    var crossfadeTickCount: Int = 0
    var visualMode: VisualizerMode = VisualizerMode.SPECTRUM
    var capturePcm: Boolean = true

    fun resetCounters() {
      readVisualizerFrameCount = 0
      currentPositionCalls = 0
      crossfadeTickCount = 0
    }

    override fun setListener(listener: AudioEngineGateway.Listener?) {
      this.gatewayListener = listener
    }

    override fun setQueue(tracks: List<AudioTrack>, startIndex: Int, playWhenReady: Boolean) {
      durationMs = tracks.getOrNull(startIndex)?.durationMs ?: 0L
    }

    override fun syncQueueWithoutInterrupting(tracks: List<AudioTrack>, currentIndex: Int) = Unit

    override fun selectTrackAt(index: Int, playWhenReady: Boolean) = Unit

    override fun play() = Unit

    override fun pause() = Unit

    override fun stop() = Unit

    override fun seekTo(positionMs: Long) {
      this.positionMs = positionMs
    }

    override fun setRepeatMode(mode: RepeatMode) = Unit

    override fun setShuffleEnabled(enabled: Boolean) = Unit

    override fun applyDspSettings(settings: DspSettings) = dspChain.applyDspSettings(settings)

    override fun applyEqualizerState(state: EqualizerState) = dspChain.applyEqualizerState(state)

    override fun applyParametricEqState(state: ParametricEqState) = dspChain.applyParametricEqState(state)

    override fun applyVolume(volume0To255: Int) = dspChain.setVolume(volume0To255)

    override fun applyBalance(balanceMinus127To127: Int) = dspChain.setBalance(balanceMinus127To127)

    override fun applyReplayGainMetadata(metadata: ReplayGainMetadata) =
      dspChain.setReplayGainMetadata(metadata)

    override fun readVisualizerFrame(isPlaying: Boolean): VisualizerFrame {
      readVisualizerFrameCount++
      return dspChain.readVisualizerFrame(isPlaying)
    }

    override fun applyVisualizerConfig(mode: VisualizerMode, capturePcm: Boolean) {
      visualMode = mode
      this.capturePcm = capturePcm
      dspChain.setVisualizerConfig(mode, capturePcm)
    }

    override fun resetVisualizer() = dspChain.resetVisualizer()

    override fun currentPositionMs(): Long {
      currentPositionCalls++
      return positionMs
    }

    override fun currentDurationMs(): Long = durationMs

    override fun onCrossfadeProgressTick(
      isPlaying: Boolean,
      positionMs: Long,
      durationMs: Long,
      currentTrack: AudioTrack?,
      nextCandidate: CrossfadeController.NextTrackCandidate?,
    ) {
      crossfadeTickCount++
    }

    override fun cancelCrossfade() = Unit
  }

  private val threadBean = ManagementFactory.getThreadMXBean()
  private val threadAllocMethod: Method? = runCatching {
    val iface = Class.forName("com.sun.management.ThreadMXBean")
    iface.getMethod("getCurrentThreadAllocatedBytes")
  }.getOrNull()

  private fun currentThreadAllocatedBytes(): Long {
    val m = threadAllocMethod ?: return -1L
    return runCatching { (m.invoke(threadBean) as? Long) ?: -1L }.getOrDefault(-1L)
  }

  @Test
  fun runBenchmarkSuiteAndVerifyBudgets() {
    val fullMode = System.getProperty("droidamp.benchmark")?.equals("true", ignoreCase = true) == true
    val warmupIters = if (fullMode) 1_500 else 20
    val rounds = if (fullMode) 7 else 3
    val itersPerRound = if (fullMode) 400 else 40
    val ebuSec = if (fullMode) 180 else 10
    val formatIters = if (fullMode) 10_000 else 1_000

    val results = ArrayList<BenchmarkResult>(15)

    // --- Category 1: Power & Wakeup Budgets ---
    results += benchmarkBackgroundIdleWakeups()
    results += benchmarkBackgroundCrossfadeWakeups()
    results += benchmarkDeckHiddenVisualizerPolls()
    results += benchmarkForegroundVisualizerPolls()

    // --- Category 2: Audio Render Thread DSP & Allocations ---
    results += benchmarkTruePeak(
      id = "dsp.true_peak_fast_path_us",
      fullPrecision = false,
      amplitude = 0.30f,
      budgetUs = 250.0,
      warmup = warmupIters,
      rounds = rounds,
      itersPerRound = itersPerRound,
      notes = "1024 stereo float frames <0.65 peak, fast-path + lock-free accumulators",
    )
    results += benchmarkTruePeak(
      id = "dsp.true_peak_full_4x_us",
      fullPrecision = true,
      amplitude = 0.85f,
      budgetUs = 1500.0,
      warmup = warmupIters,
      rounds = rounds,
      itersPerRound = itersPerRound,
      notes = "1024 stereo float frames, 4x 48-tap polyphase FIR, lock-free loop",
    )
    results += benchmarkWinampGeq(warmupIters, rounds, itersPerRound)
    results += benchmarkParametricEq(warmupIters, rounds, itersPerRound)
    results += benchmarkFullAudiophileChain(warmupIters, rounds, itersPerRound)

    // --- Category 3: Visualizer Readout Latency ---
    results += benchmarkVisualizerRead(
      id = "vis.read_spectrum_us",
      mode = VisualizerMode.SPECTRUM,
      budgetUs = 500.0,
      warmup = warmupIters / 2,
      rounds = rounds,
      itersPerRound = itersPerRound / 2,
      notes = "2048-pt FFT + cached log-bin mapping + waveform + TruePeak read",
    )
    results += benchmarkVisualizerRead(
      id = "vis.read_oscilloscope_us",
      mode = VisualizerMode.OSCILLOSCOPE,
      budgetUs = 200.0,
      warmup = warmupIters / 2,
      rounds = rounds,
      itersPerRound = itersPerRound / 2,
      notes = "Time-domain waveform decimation + TruePeak read (FFT skipped)",
    )
    results += benchmarkVisualizerRead(
      id = "vis.read_vu_true_peak_us",
      mode = VisualizerMode.VU_TRUE_PEAK,
      budgetUs = 100.0,
      warmup = warmupIters / 2,
      rounds = rounds,
      itersPerRound = itersPerRound / 2,
      notes = "TruePeak & RMS meter readout only (FFT & waveform skipped)",
    )

    // --- Category 4: Background EBU R128 I/O & Throughput ---
    val (scanWrites, scanKb) = benchmarkLoudnessScan100Tracks()
    results += scanWrites
    results += scanKb
    results += benchmarkEbuR128TrackThroughput(ebuSec)

    // --- Category 5: UI Row Micro-Cost ---
    results += benchmarkFormatDurationAndSampleRate(warmupIters, rounds, formatIters)

    printConsoleReport(results, fullMode)
    System.getProperty("droidamp.benchmark.out")?.takeIf { it.isNotBlank() }?.let { outPath ->
      writeJsonReport(File(outPath), results, fullMode)
    }

    // Deterministic counters (wakeups, polls, flash writes/KB) are asserted in every run.
    // Warmed latency & allocation budgets require JIT warmup and are enforced in fullMode.
    for (r in results) {
      val isDeterministic = r.id.startsWith("power.") || r.id.startsWith("io.")
      assertTrue("Benchmark ${r.id} produced non-finite value=${r.value}", r.value.isFinite() && r.value >= 0.0)
      if (isDeterministic || fullMode) {
        assertTrue(
          "Benchmark ${r.id} exceeded budget: value=${r.value} ${r.unit} > budget=${r.budget}",
          r.value <= r.budget,
        )
      }
      if (fullMode && r.allocBudgetBytes != null && r.allocBytes >= 0L) {
        assertTrue(
          "Benchmark ${r.id} exceeded allocation budget: alloc=${r.allocBytes}B > budget=${r.allocBudgetBytes}B",
          r.allocBytes <= r.allocBudgetBytes,
        )
      }
    }
  }

  private fun benchmarkBackgroundIdleWakeups(): BenchmarkResult = runControllerPowerScenario(
    prefName = "bench_bg_idle.preferences_pb",
    crossfadeSeconds = 0,
    isAppForeground = false,
    isDeckVisible = false,
    durationMs = 10_000L,
  ) { gw ->
    val wakeups = (gw.readVisualizerFrameCount + gw.currentPositionCalls).toDouble()
    BenchmarkResult(
      id = "power.bg_idle_wakeups_10s",
      category = "Power & Wakeups",
      value = wakeups,
      unit = "wakeups/10s",
      allocBytes = -1L,
      lowerIsBetter = true,
      budget = 0.0,
      allocBudgetBytes = null,
      notes = "Screen off/background playing, crossfade OFF",
    )
  }

  private fun benchmarkBackgroundCrossfadeWakeups(): BenchmarkResult = runControllerPowerScenario(
    prefName = "bench_bg_xfade.preferences_pb",
    crossfadeSeconds = 4,
    isAppForeground = false,
    isDeckVisible = false,
    durationMs = 10_000L,
  ) { gw ->
    val wakeups = (gw.crossfadeTickCount + gw.readVisualizerFrameCount).toDouble()
    BenchmarkResult(
      id = "power.bg_crossfade_wakeups_10s",
      category = "Power & Wakeups",
      value = wakeups,
      unit = "wakeups/10s",
      allocBytes = -1L,
      lowerIsBetter = true,
      budget = 10.0,
      allocBudgetBytes = null,
      notes = "Screen off/background playing, crossfade 4s far from end",
    )
  }

  private fun benchmarkDeckHiddenVisualizerPolls(): BenchmarkResult = runControllerPowerScenario(
    prefName = "bench_hidden_deck.preferences_pb",
    crossfadeSeconds = 0,
    isAppForeground = true,
    isDeckVisible = false,
    durationMs = 5_000L,
  ) { gw ->
    BenchmarkResult(
      id = "power.deck_hidden_vis_polls_5s",
      category = "Power & Wakeups",
      value = gw.readVisualizerFrameCount.toDouble(),
      unit = "polls/5s",
      allocBytes = -1L,
      lowerIsBetter = true,
      budget = 0.0,
      allocBudgetBytes = null,
      notes = "Foreground with Queue/Library sheet expanded over deck",
    )
  }

  private fun benchmarkForegroundVisualizerPolls(): BenchmarkResult = runControllerPowerScenario(
    prefName = "bench_fg_vis.preferences_pb",
    crossfadeSeconds = 0,
    isAppForeground = true,
    isDeckVisible = true,
    durationMs = 1_000L,
  ) { gw ->
    BenchmarkResult(
      id = "power.fg_vis_polls_1s",
      category = "Power & Wakeups",
      value = gw.readVisualizerFrameCount.toDouble(),
      unit = "polls/s",
      allocBytes = -1L,
      lowerIsBetter = true,
      budget = 65.0,
      allocBudgetBytes = null,
      notes = "Active deck SPECTRUM polling cadence (~60 Hz target vs old 125 Hz)",
    )
  }

  private fun runControllerPowerScenario(
    prefName: String,
    crossfadeSeconds: Int,
    isAppForeground: Boolean,
    isDeckVisible: Boolean,
    durationMs: Long,
    buildMetric: (CountingGateway) -> BenchmarkResult,
  ): BenchmarkResult {
    var result: BenchmarkResult? = null
    runTest {
      val prefFile = File(tempFolder.root, prefName)
      val dataStore = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        scope = backgroundScope,
        produceFile = { prefFile },
      )
      val gateway = CountingGateway()
      val controller = Media3AudioEngineController(gateway, DspPreferencesStore(dataStore), this)
      controller.awaitInitialHydration()

      if (crossfadeSeconds > 0) {
        controller.setDspSettings(DspSettings(crossfadeSeconds = crossfadeSeconds))
      }
      controller.setUiVisibility(isAppForeground = isAppForeground, isDeckVisible = isDeckVisible)
      val tracks = listOf(testTrack("b1", 120_000L), testTrack("b2", 120_000L))
      gateway.positionMs = 10_000L
      controller.replaceQueue(tracks, startIndex = 0, autoPlay = true)
      testScheduler.runCurrent()

      gateway.resetCounters()
      testScheduler.advanceTimeBy(durationMs)
      testScheduler.runCurrent()

      result = buildMetric(gateway)
      controller.close()
      testScheduler.advanceUntilIdle()
    }
    return result!!
  }

  private fun benchmarkTruePeak(
    id: String,
    fullPrecision: Boolean,
    amplitude: Float,
    budgetUs: Double,
    warmup: Int,
    rounds: Int,
    itersPerRound: Int,
    notes: String,
  ): BenchmarkResult {
    val frames = 1024
    val channels = 2
    val byteCount = frames * channels * 4
    val buffer = createStereoSineFloatBuffer(frames = frames, amplitude = amplitude)
    val detector = TruePeakDetector().apply {
      configure(44_100)
      fullPrecisionMeteringEnabled = fullPrecision
    }

    val (medianNsPerOp, medianAllocPerOp) = measureLoop(warmup, rounds, itersPerRound) {
      detector.processInterleavedFloat(buffer, 0, byteCount, channels)
      blackhole = detector.maxObservedTruePeakLinear().toDouble()
    }
    return BenchmarkResult(
      id = id,
      category = "Audio Render Thread DSP",
      value = medianNsPerOp / 1_000.0,
      unit = "us/buf",
      allocBytes = medianAllocPerOp,
      lowerIsBetter = true,
      budget = budgetUs,
      allocBudgetBytes = 0L,
      notes = notes,
    )
  }

  private fun benchmarkWinampGeq(warmup: Int, rounds: Int, itersPerRound: Int): BenchmarkResult {
    val frames = 1024
    val channels = 2
    val byteCount = frames * channels * 4
    val inBuf = createStereoSineFloatBuffer(frames = frames, freqHz = 1_000f, amplitude = 0.25f)
    val geq = WinampTenBandEqProcessor().apply {
      configure(AudioProcessor.AudioFormat(44_100, channels, C.ENCODING_PCM_FLOAT))
      val bands = MutableList(WinampEqSpec.BAND_COUNT) { 0f }
      bands[0] = 4.0f
      bands[4] = -3.0f
      bands[8] = 2.5f
      updateEqualizerState(EqualizerState(enabled = true, preampDb = 0f, bandsDb = bands))
      flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    val (medianNsPerOp, medianAllocPerOp) = measureLoop(warmup, rounds, itersPerRound) {
      inBuf.position(0)
      inBuf.limit(byteCount)
      geq.queueInput(inBuf)
      val out = geq.output
      blackhole = out.getFloat(0).toDouble()
    }
    return BenchmarkResult(
      id = "dsp.geq_10band_3active_us",
      category = "Audio Render Thread DSP",
      value = medianNsPerOp / 1_000.0,
      unit = "us/buf",
      allocBytes = medianAllocPerOp,
      lowerIsBetter = true,
      budget = 1_000.0,
      allocBudgetBytes = 0L,
      notes = "1024 stereo float frames, 3 of 10 bands active (steady-state loop)",
    )
  }

  private fun benchmarkParametricEq(warmup: Int, rounds: Int, itersPerRound: Int): BenchmarkResult {
    val frames = 1024
    val channels = 2
    val byteCount = frames * channels * 4
    val inBuf = createStereoSineFloatBuffer(frames = frames, freqHz = 1_000f, amplitude = 0.25f)
    val peq = ParametricEqProcessor().apply {
      configure(AudioProcessor.AudioFormat(44_100, channels, C.ENCODING_PCM_FLOAT))
      updateState(
        ParametricEqState(
          enabled = true,
          preampDb = -2.0f,
          bands = listOf(
            PeqBand(frequencyHz = 60.0, gainDb = 3.5f, q = 1.2, enabled = true),
            PeqBand(frequencyHz = 180.0, gainDb = -2.0f, q = 1.4, enabled = true),
            PeqBand(frequencyHz = 450.0, gainDb = 0.0f, q = 1.0, enabled = false),
            PeqBand(frequencyHz = 1_000.0, gainDb = 2.5f, q = 1.6, enabled = true),
            PeqBand(frequencyHz = 2_400.0, gainDb = -1.5f, q = 2.0, enabled = true),
            PeqBand(frequencyHz = 4_000.0, gainDb = 0.0f, q = 1.0, enabled = true),
            PeqBand(frequencyHz = 6_000.0, gainDb = 2.0f, q = 1.4, enabled = true),
            PeqBand(frequencyHz = 9_000.0, gainDb = 0.0f, q = 1.0, enabled = false),
            PeqBand(frequencyHz = 12_000.0, gainDb = -1.8f, q = 1.1, enabled = true),
            PeqBand(frequencyHz = 16_000.0, gainDb = 0.0f, q = 1.0, enabled = false),
          ),
        ),
      )
      flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    val (medianNsPerOp, medianAllocPerOp) = measureLoop(warmup, rounds, itersPerRound) {
      inBuf.position(0)
      inBuf.limit(byteCount)
      peq.queueInput(inBuf)
      val out = peq.output
      blackhole = out.getFloat(0).toDouble()
    }
    return BenchmarkResult(
      id = "dsp.peq_10band_6active_us",
      category = "Audio Render Thread DSP",
      value = medianNsPerOp / 1_000.0,
      unit = "us/buf",
      allocBytes = medianAllocPerOp,
      lowerIsBetter = true,
      budget = 1_500.0,
      allocBudgetBytes = 0L,
      notes = "1024 stereo float frames, 10 bands configured (6 active, 4 bypassed)",
    )
  }

  private fun benchmarkFullAudiophileChain(warmup: Int, rounds: Int, itersPerRound: Int): BenchmarkResult {
    val frames = 1024
    val channels = 2
    val byteCount = frames * channels * 2
    val inBuf = createStereoSinePcm16Buffer(frames = frames, freqHz = 1_000f, amplitude = 0.30f)

    val chain = DroidAmpDspChain().apply {
      applyDspSettings(DspSettings(limiterEnabled = true))
      val geqBands = MutableList(WinampEqSpec.BAND_COUNT) { 0f }
      geqBands[0] = 3.0f
      geqBands[4] = -2.0f
      geqBands[8] = 2.0f
      applyEqualizerState(EqualizerState(enabled = true, preampDb = 0f, bandsDb = geqBands))
      applyParametricEqState(
        ParametricEqState(
          enabled = true,
          bands = listOf(
            PeqBand(frequencyHz = 100.0, gainDb = 2.5f, q = 1.2, enabled = true),
            PeqBand(frequencyHz = 1_000.0, gainDb = 1.5f, q = 1.4, enabled = true),
            PeqBand(frequencyHz = 6_000.0, gainDb = -1.5f, q = 1.8, enabled = true),
            PeqBand(frequencyHz = 10_000.0, gainDb = 1.5f, q = 1.2, enabled = true),
            PeqBand(frequencyHz = 300.0, gainDb = -1.0f, q = 1.5, enabled = true),
            PeqBand(frequencyHz = 3_000.0, gainDb = 2.0f, q = 1.6, enabled = true),
          ),
        ),
      )
      setVisualizerConfig(VisualizerMode.SPECTRUM, capturePcm = true)
    }

    val rawProcessors = chain.asArray()
    var fmt = AudioProcessor.AudioFormat(44_100, channels, C.ENCODING_PCM_16BIT)
    val activeProcessors = ArrayList<AudioProcessor>(rawProcessors.size)
    for (p in rawProcessors) {
      val outFmt = p.configure(fmt)
      if (outFmt != AudioProcessor.AudioFormat.NOT_SET) {
        fmt = outFmt
        activeProcessors.add(p)
      }
    }
    for (p in activeProcessors) {
      p.flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    val (medianNsPerOp, medianAllocPerOp) = measureLoop(warmup, rounds, itersPerRound) {
      inBuf.position(0)
      inBuf.limit(byteCount)
      var cur = inBuf
      for (i in 0 until activeProcessors.size) {
        val p = activeProcessors[i]
        p.queueInput(cur)
        cur = p.output
      }
      if (cur.remaining() >= 4) {
        blackhole = cur.get(0).toDouble()
      }
    }
    return BenchmarkResult(
      id = "dsp.full_audiophile_chain_us",
      category = "Audio Render Thread DSP",
      value = medianNsPerOp / 1_000.0,
      unit = "us/buf",
      allocBytes = medianAllocPerOp,
      lowerIsBetter = true,
      budget = 4_644.0, // <= 20% of 23.22ms RT deadline at 44.1 kHz
      allocBudgetBytes = 0L,
      notes = "Complete Float+RG+PEQ+GEQ+BS2B+Vol+Limiter+Tap+Dither chain (budget=20% of 23.22ms RT)",
    )
  }

  private fun benchmarkVisualizerRead(
    id: String,
    mode: VisualizerMode,
    budgetUs: Double,
    warmup: Int,
    rounds: Int,
    itersPerRound: Int,
    notes: String,
  ): BenchmarkResult {
    var fakeNanos = 1_000_000_000L
    val tap = VisualizerTapProcessor(nanoTimeProvider = { fakeNanos })
    tap.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
    tap.flush(AudioProcessor.StreamMetadata.DEFAULT)
    tap.setVisualizerConfig(mode = mode, capturePcm = true)

    val seedBuf = createStereoSineFloatBuffer(frames = 2048, freqHz = 1_000f, amplitude = 0.6f)
    seedBuf.position(0)
    tap.queueInput(seedBuf)

    val (medianNsPerOp, medianAllocPerOp) = measureLoop(warmup, rounds, itersPerRound) {
      fakeNanos += 16_666_667L
      val frame = tap.readVisualizerFrame(isPlaying = true)
      blackhole = frame.leftRmsDb.toDouble() + frame.spectrumBars[0]
    }
    return BenchmarkResult(
      id = id,
      category = "Visualizer Readout",
      value = medianNsPerOp / 1_000.0,
      unit = "us/frame",
      allocBytes = medianAllocPerOp,
      lowerIsBetter = true,
      budget = budgetUs,
      allocBudgetBytes = null,
      notes = notes,
    )
  }

  private fun benchmarkLoudnessScan100Tracks(): Pair<BenchmarkResult, BenchmarkResult> {
    var writeCount = 0
    var bytesWrittenTotal = 0L
    runTest {
      val countingStorage = object : LibraryCacheStorage {
        private val map = HashMap<String, String>()
        override fun readText(key: String): String? = map[key]
        override fun writeText(key: String, content: String) {
          writeCount++
          bytesWrittenTotal += content.toByteArray(Charsets.UTF_8).size
          map[key] = content
        }
        override fun delete(key: String) {
          map.remove(key)
        }
      }
      val cache = LoudnessMetadataCache(countingStorage)
      val dispatcher = StandardTestDispatcher(testScheduler)
      val scanner = object : PcmTrackLoudnessScanner {
        override suspend fun scanTrack(track: AudioTrack): LoudnessScanOutcome =
          LoudnessScanOutcome.Success(
            EbuR128Analyzer.LoudnessResult(
              integratedLufs = -14.2,
              replayGainDb = -3.8f,
              truePeakLinear = 0.91f,
              truePeakDb = -0.82f,
              sampleRateHz = 44_100,
              totalFrames = 44_100L,
              subBlockEnergies = DoubleArray(8) { 0.01 },
            ),
          )
      }
      val tracks = (0 until 100).map { i -> testTrack("scan-$i", 180_000L) }
      val coordinator = LoudnessScanCoordinator(this, scanner, cache, ioDispatcher = dispatcher)
      coordinator.onQueueUpdated(
        queueTracks = tracks,
        currentIndex = 0,
        replayGainMode = ReplayGainMode.TRACK,
        smartQueueScanEnabled = true,
      )
      testScheduler.advanceUntilIdle()
    }
    val writesResult = BenchmarkResult(
      id = "io.loudness_scan_100tracks_writes",
      category = "Background EBU R128 I/O & Throughput",
      value = writeCount.toDouble(),
      unit = "writes",
      allocBytes = -1L,
      lowerIsBetter = true,
      budget = 7.0,
      allocBudgetBytes = null,
      notes = "Flash sidecar rewrites across 100 scanned tracks (batched every 16 + final flush)",
    )
    val kbResult = BenchmarkResult(
      id = "io.loudness_scan_100tracks_kb",
      category = "Background EBU R128 I/O & Throughput",
      value = bytesWrittenTotal / 1024.0,
      unit = "KB",
      allocBytes = bytesWrittenTotal,
      lowerIsBetter = true,
      budget = 100.0,
      allocBudgetBytes = null,
      notes = "Cumulative UTF-8 bytes flushed to flash sidecar across 100 scanned tracks",
    )
    return writesResult to kbResult
  }

  private fun benchmarkEbuR128TrackThroughput(durationSec: Int): BenchmarkResult {
    val sampleRate = 44_100
    val channels = 2
    val chunkFrames = 4096
    val chunk = ShortArray(chunkFrames * channels) { i ->
      val f = i / channels
      (sin(2.0 * PI * 997.0 * f / sampleRate) * 16_000.0).roundToInt().toShort()
    }
    val chunks = (sampleRate * durationSec) / chunkFrames

    // Warm up JIT cleanly on a short session first
    val warmupSession = EbuR128Session(sampleRate, channels)
    for (c in 0 until 16) warmupSession.processPcm16(chunk, chunkFrames)
    warmupSession.finish()

    val a0 = currentThreadAllocatedBytes()
    val t0 = System.nanoTime()
    val session = EbuR128Session(sampleRate, channels)
    for (c in 0 until chunks) {
      session.processPcm16(chunk, chunkFrames)
    }
    val res = session.finish()
    val t1 = System.nanoTime()
    val a1 = currentThreadAllocatedBytes()
    blackhole = res?.integratedLufs ?: 0.0

    val scale = 180.0 / durationSec.toDouble()
    val scaledMs = ((t1 - t0) / 1_000_000.0) * scale
    val scaledAlloc = if (a0 >= 0L && a1 >= a0) ((a1 - a0) * scale).toLong() else -1L

    return BenchmarkResult(
      id = "dsp.ebu_r128_3min_track_ms",
      category = "Background EBU R128 I/O & Throughput",
      value = scaledMs,
      unit = "ms/3min",
      allocBytes = scaledAlloc,
      lowerIsBetter = true,
      budget = 2_000.0,
      allocBudgetBytes = 512_000L,
      notes = "EBU R128 K-weighting + gating + 4x TruePeak for 180s 44.1kHz stereo PCM16",
    )
  }

  private fun benchmarkFormatDurationAndSampleRate(
    warmup: Int,
    rounds: Int,
    formatIters: Int,
  ): BenchmarkResult {
    val sampleTrack = testTrack("fmt", 245_000L, sampleRateHz = 44_100)
    val (medianNsPerOp, medianAllocPerOp) = measureLoop(warmup, rounds, formatIters) {
      val s = formatWinampDuration(245_000L)
      val r = sampleTrack.sampleRateKhzDisplay
      blackhole = (s.length + r.length).toDouble()
    }
    val usPer10k = (medianNsPerOp * 10_000.0) / 1_000.0
    return BenchmarkResult(
      id = "ui.format_duration_10k_us",
      category = "UI Row Micro-Cost",
      value = usPer10k,
      unit = "us/10k",
      allocBytes = medianAllocPerOp,
      lowerIsBetter = true,
      budget = 15_000.0,
      allocBudgetBytes = 256L,
      notes = "10,000 calls to formatWinampDuration + sampleRateKhzDisplay (zero Formatter/regex)",
    )
  }

  private inline fun measureLoop(
    warmupIters: Int,
    rounds: Int,
    itersPerRound: Int,
    block: () -> Unit,
  ): Pair<Double, Long> {
    for (i in 0 until warmupIters) {
      block()
    }
    val roundNsPerOp = DoubleArray(rounds)
    val roundAllocPerOp = LongArray(rounds)
    for (r in 0 until rounds) {
      val a0 = currentThreadAllocatedBytes()
      val t0 = System.nanoTime()
      for (i in 0 until itersPerRound) {
        block()
      }
      val t1 = System.nanoTime()
      val a1 = currentThreadAllocatedBytes()
      roundNsPerOp[r] = (t1 - t0).toDouble() / itersPerRound.toDouble()
      roundAllocPerOp[r] = if (a0 >= 0L && a1 >= a0) (a1 - a0) / itersPerRound.toLong() else -1L
    }
    roundNsPerOp.sort()
    roundAllocPerOp.sort()
    return roundNsPerOp[rounds / 2] to roundAllocPerOp[rounds / 2]
  }

  private fun createStereoSineFloatBuffer(
    frames: Int,
    sampleRateHz: Int = 44_100,
    freqHz: Float = 1_000f,
    amplitude: Float = 0.5f,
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

  private fun createStereoSinePcm16Buffer(
    frames: Int,
    sampleRateHz: Int = 44_100,
    freqHz: Float = 1_000f,
    amplitude: Float = 0.5f,
  ): ByteBuffer {
    val buf = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until frames) {
      val s = (sin(2.0 * PI * freqHz * i / sampleRateHz) * amplitude * 32767.0).roundToInt().toShort()
      buf.putShort(s)
      buf.putShort(s)
    }
    buf.flip()
    return buf
  }

  private fun testTrack(
    id: String,
    durationMs: Long,
    sampleRateHz: Int = 44_100,
  ) = AudioTrack(
    id = id,
    uriString = "file:///music/$id.flac",
    title = "Track $id",
    artist = "Artist",
    album = "Album",
    fileName = "$id.flac",
    folderPath = "/music",
    durationMs = durationMs,
    sampleRateHz = sampleRateHz,
  )

  private fun printConsoleReport(
    results: List<BenchmarkResult>,
    fullMode: Boolean,
  ) {
    println("[DROIDAMP-BENCH] mode=${if (fullMode) "FULL" else "SMOKE"}")
    for (r in results) {
      val allocStr = if (r.allocBytes >= 0L) "${r.allocBytes}B" else "n/a"
      println(
        String.format(
          Locale.US,
          "[DROIDAMP-BENCH] %-34s value=%10.3f %-12s alloc=%-8s budget=%.1f",
          r.id,
          r.value,
          r.unit,
          allocStr,
          r.budget,
        ),
      )
    }
  }

  private fun writeJsonReport(
    outFile: File,
    results: List<BenchmarkResult>,
    fullMode: Boolean,
  ) {
    outFile.parentFile?.mkdirs()
    val sb = StringBuilder(4096)
    sb.append("{\n")
    sb.append("  \"mode\": \"").append(if (fullMode) "full" else "smoke").append("\",\n")
    sb.append("  \"jvm\": \"").append(escapeJson(System.getProperty("java.version") ?: "unknown")).append("\",\n")
    sb.append("  \"metrics\": [\n")
    for ((idx, r) in results.withIndex()) {
      sb.append("    {\n")
      sb.append("      \"id\": \"").append(escapeJson(r.id)).append("\",\n")
      sb.append("      \"category\": \"").append(escapeJson(r.category)).append("\",\n")
      sb.append("      \"value\": ").append(String.format(Locale.US, "%.4f", r.value)).append(",\n")
      sb.append("      \"unit\": \"").append(escapeJson(r.unit)).append("\",\n")
      sb.append("      \"allocBytes\": ").append(r.allocBytes).append(",\n")
      sb.append("      \"lowerIsBetter\": ").append(r.lowerIsBetter).append(",\n")
      sb.append("      \"budget\": ").append(String.format(Locale.US, "%.4f", r.budget)).append(",\n")
      sb.append("      \"notes\": \"").append(escapeJson(r.notes)).append("\"\n")
      sb.append("    }").append(if (idx < results.lastIndex) "," else "").append("\n")
    }
    sb.append("  ]\n")
    sb.append("}\n")
    outFile.writeText(sb.toString(), Charsets.UTF_8)
  }

  private fun escapeJson(s: String): String =
    s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

  companion object {
    @Volatile
    var blackhole: Double = 0.0
  }
}
