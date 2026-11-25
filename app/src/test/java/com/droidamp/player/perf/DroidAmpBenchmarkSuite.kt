package com.droidamp.player.perf

import androidx.annotation.OptIn
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.audiophile.AutoEqTxtCodec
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
import com.droidamp.player.domain.contract.AutoEqRule
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ChannelMode
import com.droidamp.player.domain.model.ClassicWinampPresets
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.FolderEntry
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaylistSortOrder
import com.droidamp.player.domain.model.RepeatMode
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.domain.model.StorageBackend
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.domain.model.VisualizerMode
import com.droidamp.player.domain.model.WinampEqSpec
import com.droidamp.player.domain.model.formatWinampDuration
import com.droidamp.player.interop.AutoEqMatcher
import com.droidamp.player.interop.WinampPlaylistCodec
import com.droidamp.player.skin.wsz.WszArchiveParser
import com.droidamp.player.storage.AudioMetadataExtractor
import com.droidamp.player.storage.AudioMetadataProbe
import com.droidamp.player.storage.CachedLibrarySnapshot
import com.droidamp.player.storage.LibraryCacheStorage
import com.droidamp.player.storage.LibraryMetadataCache
import com.droidamp.player.storage.MediaStoreAudioRecord
import com.droidamp.player.storage.MediaStoreGateway
import com.droidamp.player.storage.MediaStoreMusicSourceRepository
import com.droidamp.player.storage.MediaStorePlaylistFileRecord
import com.droidamp.player.storage.MediaStorePlaylistRecord
import com.droidamp.player.storage.ProbedAudioMetadata
import com.droidamp.player.storage.SafDocumentNode
import com.droidamp.player.storage.SafMusicSourceRepository
import com.droidamp.player.storage.SafTreeGateway
import com.droidamp.player.storage.StoragePreferencesStore
import com.droidamp.player.storage.SwitchingMusicSourceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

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
    val storageTracks = if (fullMode) 10_000 else 500
    val storagePlTracks = if (fullMode) 5_000 else 400
    val storagePlEntries = if (fullMode) 500 else 50
    val playlistCodecTracks = if (fullMode) 5_000 else 400
    val queueTracks = if (fullMode) 5_000 else 400

    val results = ArrayList<BenchmarkResult>(30)

    // --- Category 1: Power & Wakeups Budgets ---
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

    // --- Category 6: Cold Start & Duplicate I/O ---
    results += benchmarkStartupColdCacheLoads()

    // --- Category 7: Storage Cache & Indexing ---
    val (cacheSaveMetric, cacheLoadMetric) = benchmarkLibraryCacheSaveAndLoad(fullMode, storageTracks)
    results += cacheSaveMetric
    results += cacheLoadMetric
    results += benchmarkMediaStoreTreeBuild(fullMode, storageTracks)
    results += benchmarkMediaStorePlaylistResolve(fullMode, storagePlTracks, storagePlEntries)

    // --- Category 8: Skin Archive Parsing ---
    val wszFixture = buildBenchmarkWszArchiveBytes()
    results += benchmarkWszParseFull(fullMode, wszFixture)
    results += benchmarkWszPreviewHeaderParse(fullMode, wszFixture)

    // --- Category 9: Interop Parsers & Matchers ---
    results += benchmarkPlaylistM3u8Codec(fullMode, playlistCodecTracks)
    results += benchmarkPlaylistPlsCodec(fullMode, playlistCodecTracks)
    results += benchmarkAutoEqMatcher200Rules(fullMode)
    results += benchmarkAutoEqTxtCodecParse(fullMode)

    // --- Category 10: Large Queue Operations ---
    results += benchmarkQueueSort(fullMode, queueTracks)
    results += benchmarkQueueRandomize(fullMode, queueTracks)
    results += benchmarkQueueCrop(fullMode, queueTracks)

    printConsoleReport(results, fullMode)
    System.getProperty("droidamp.benchmark.out")?.takeIf { it.isNotBlank() }?.let { outPath ->
      writeJsonReport(File(outPath), results, fullMode)
    }

    // Deterministic counters (wakeups, polls, flash writes/KB, startup loads) are asserted in every run.
    // Warmed latency & allocation budgets require JIT warmup and are enforced in fullMode.
    for (r in results) {
      val isDeterministic = r.id.startsWith("power.") || r.id.startsWith("io.") || r.id.startsWith("startup.")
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

  private fun benchmarkStartupColdCacheLoads(): BenchmarkResult {
    var readCount = 0
    runBlocking {
      val savedDeferred = CompletableDeferred<Unit>()
      var countReads = false
      val countingStorage = object : LibraryCacheStorage {
        private val map = HashMap<String, String>()
        override fun readText(key: String): String? {
          if (countReads) readCount++
          return map[key]
        }
        override fun writeText(key: String, content: String) {
          map[key] = content
          if (countReads) savedDeferred.complete(Unit)
        }
        override fun delete(key: String) {
          map.remove(key)
        }
      }
      val cache = LibraryMetadataCache(countingStorage)
      val treeUri = "content://tree/coldMusic"
      val rootDocUri = "content://tree/coldMusic/document/root"
      val seededTracks = (0 until 20).map { i -> testTrack("cold-$i", 180_000L) }
      cache.save(
        CachedLibrarySnapshot(
          backend = StorageBackend.SAF,
          roots = listOf(FolderEntry(treeUri, "ColdMusic", listOf("ColdMusic"), 20, 0)),
          tracks = seededTracks,
          updatedAtEpochMs = 1_700_000_000L,
        ),
      )

      val safGateway = object : SafTreeGateway {
        private val children = seededTracks.map { t ->
          SafDocumentNode(t.uriString, t.fileName, false, "audio/flac")
        }
        override fun takePersistablePermission(treeUriString: String): Boolean = true
        override fun releasePersistablePermission(treeUriString: String) {}
        override fun getPersistedReadTreeUris(): Set<String> = setOf(treeUri)
        override fun isTreeAccessible(treeUriString: String): Boolean = treeUriString == treeUri
        override fun getTreeRootNode(treeUriString: String): SafDocumentNode =
          SafDocumentNode(rootDocUri, "ColdMusic", true)
        override fun listChildren(treeUriString: String, directoryUriString: String): List<SafDocumentNode>? =
          if (directoryUriString == rootDocUri) children else emptyList()
        override fun readTextFile(documentUriString: String): String? = null
        override fun writeTextFile(
          treeUriString: String,
          directoryUriString: String,
          fileName: String,
          mimeType: String,
          content: String,
        ): SafDocumentNode? = null
      }
      val msGateway = object : MediaStoreGateway {
        override fun hasAudioReadPermission(): Boolean = false
        override fun queryAudioTracks(): List<MediaStoreAudioRecord> = emptyList()
        override fun queryPlaylists(): List<MediaStorePlaylistRecord> = emptyList()
        override fun queryPlaylistFiles(): List<MediaStorePlaylistFileRecord> = emptyList()
        override fun readTextFile(uriOrPath: String): String? = null
        override fun writeM3u8PlaylistFile(fileName: String, content: String): MediaStorePlaylistFileRecord? = null
      }

      val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
      val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        val prefFile = File(tempFolder.root, "bench_cold_cache.preferences_pb")
        prefFile.delete()
        val ds = PreferenceDataStoreFactory.create(
          corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
          scope = dataScope,
          produceFile = { prefFile },
        )
        val prefsStore = StoragePreferencesStore(ds)
        prefsStore.setStorageBackend(StorageBackend.SAF)
        prefsStore.addSafRoot(treeUri, "ColdMusic")

        val extractor = AudioMetadataExtractor(
          probe = object : AudioMetadataProbe {
            override fun probe(uriString: String): ProbedAudioMetadata? = null
          },
          ioDispatcher = Dispatchers.Unconfined,
        )
        val safRepo = SafMusicSourceRepository(
          gateway = safGateway,
          preferencesStore = prefsStore,
          metadataExtractor = extractor,
          scope = repoScope,
          ioDispatcher = Dispatchers.Default,
        )
        val msRepo = MediaStoreMusicSourceRepository(
          gateway = msGateway,
          metadataExtractor = extractor,
          ioDispatcher = Dispatchers.Default,
        )

        countReads = true
        SwitchingMusicSourceRepository(
          safRepository = safRepo,
          mediaStoreRepository = msRepo,
          preferencesStore = prefsStore,
          scope = repoScope,
          metadataCache = cache,
          ioDispatcher = Dispatchers.Default,
        )
        withTimeout(5_000L) {
          savedDeferred.await()
        }
      } finally {
        repoScope.cancel()
        dataScope.cancel()
      }
    }
    return BenchmarkResult(
      id = "startup.cold_cache_loads",
      category = "Cold Start & I/O",
      value = readCount.toDouble(),
      unit = "loads",
      allocBytes = -1L,
      lowerIsBetter = true,
      budget = 1.0,
      allocBudgetBytes = null,
      notes = "Metadata cache TSV loads during cold start + initial reconcile (target: 1)",
    )
  }

  private fun benchmarkLibraryCacheSaveAndLoad(
    fullMode: Boolean,
    trackCount: Int,
  ): Pair<BenchmarkResult, BenchmarkResult> {
    val map = HashMap<String, String>(4)
    val storage = object : LibraryCacheStorage {
      override fun readText(key: String): String? = map[key]
      override fun writeText(key: String, content: String) {
        map[key] = content
      }
      override fun delete(key: String) {
        map.remove(key)
      }
    }
    val cache = LibraryMetadataCache(storage)
    val roots = listOf(
      FolderEntry("content://tree/music", "Music Collection", listOf("Music Collection"), trackCount, 400),
    )
    val tracks = (0 until trackCount).map { i ->
      val folderIdx = i / 25
      val needsEscape = (i % 20 == 0)
      AudioTrack(
        id = "ms-$i",
        uriString = "content://media/external/audio/media/$i",
        title = if (needsEscape) "Title %$i\tEdit" else "Track Number $i",
        artist = "Artist ${folderIdx / 2}",
        album = "Album $folderIdx",
        fileName = "%02d_track_%05d.flac".format(Locale.US, (i % 25) + 1, i),
        folderPath = "Music/Artist_${folderIdx / 2}/Album_$folderIdx",
        durationMs = 180_000L + (i % 90) * 1_000L,
        bitrateKbps = 960,
        sampleRateHz = if (i % 4 == 0) 96_000 else 44_100,
        channelMode = if (i % 17 == 0) ChannelMode.MONO else ChannelMode.STEREO,
      )
    }
    val snapshot = CachedLibrarySnapshot(
      backend = StorageBackend.SAF,
      roots = roots,
      tracks = tracks,
      updatedAtEpochMs = 1_700_000_000L,
    )

    val warmup = if (fullMode) 15 else 2
    val rounds = if (fullMode) 5 else 2
    val iters = if (fullMode) 8 else 2

    val (saveNs, saveAlloc) = measureLoop(warmup, rounds, iters) {
      cache.save(snapshot)
      blackhole = (map["saf_index.tsv"]?.length ?: 0).toDouble()
    }
    val (loadNs, loadAlloc) = measureLoop(warmup, rounds, iters) {
      val loaded = cache.load(StorageBackend.SAF)!!
      blackhole = loaded.tracks.size.toDouble()
    }

    val saveResult = BenchmarkResult(
      id = "storage.cache_save_10k_ms",
      category = "Storage Cache & Indexing",
      value = saveNs / 1_000_000.0,
      unit = "ms/10k",
      allocBytes = saveAlloc,
      lowerIsBetter = true,
      budget = 1_500.0,
      allocBudgetBytes = null,
      notes = "LibraryMetadataCache.save TSV serialization ($trackCount tracks)",
    )
    val loadResult = BenchmarkResult(
      id = "storage.cache_load_10k_ms",
      category = "Storage Cache & Indexing",
      value = loadNs / 1_000_000.0,
      unit = "ms/10k",
      allocBytes = loadAlloc,
      lowerIsBetter = true,
      budget = 1_500.0,
      allocBudgetBytes = null,
      notes = "LibraryMetadataCache.load TSV deserialization ($trackCount tracks)",
    )
    return saveResult to loadResult
  }

  private fun benchmarkMediaStoreTreeBuild(
    fullMode: Boolean,
    trackCount: Int,
  ): BenchmarkResult {
    val records = buildMediaStoreRecords(trackCount)
    val gateway = object : MediaStoreGateway {
      override fun hasAudioReadPermission(): Boolean = true
      override fun queryAudioTracks(): List<MediaStoreAudioRecord> = records
      override fun queryPlaylists(): List<MediaStorePlaylistRecord> = emptyList()
      override fun queryPlaylistFiles(): List<MediaStorePlaylistFileRecord> = emptyList()
      override fun readTextFile(uriOrPath: String): String? = null
      override fun writeM3u8PlaylistFile(fileName: String, content: String): MediaStorePlaylistFileRecord? = null
    }
    val directDispatcher = object : CoroutineDispatcher() {
      override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }
    val extractor = AudioMetadataExtractor(
      probe = object : AudioMetadataProbe {
        override fun probe(uriString: String): ProbedAudioMetadata? = null
      },
      ioDispatcher = directDispatcher,
    )
    val repo = MediaStoreMusicSourceRepository(
      gateway = gateway,
      metadataExtractor = extractor,
      ioDispatcher = directDispatcher,
    )

    val warmup = if (fullMode) 15 else 2
    val rounds = if (fullMode) 5 else 2
    val iters = if (fullMode) 6 else 2

    val (medianNs, medianAlloc) = measureLoop(warmup, rounds, iters) {
      runBlocking {
        repo.refreshRoots()
        blackhole = repo.linkedRoots.value.firstOrNull()?.subfolderCount?.toDouble() ?: 0.0
      }
    }
    return BenchmarkResult(
      id = "storage.ms_tree_10k_ms",
      category = "Storage Cache & Indexing",
      value = medianNs / 1_000_000.0,
      unit = "ms/10k",
      allocBytes = medianAlloc,
      lowerIsBetter = true,
      budget = 1_500.0,
      allocBudgetBytes = null,
      notes = "MediaStore buildVirtualTree across $trackCount tracks in ~400 folders",
    )
  }

  private fun benchmarkMediaStorePlaylistResolve(
    fullMode: Boolean,
    trackCount: Int,
    entryCount: Int,
  ): BenchmarkResult {
    val records = buildMediaStoreRecords(trackCount)
    val playlistContent = buildString(entryCount * 64) {
      append("#EXTM3U\n")
      for (i in 0 until entryCount) {
        val targetIdx = (i * (trackCount / entryCount)).coerceAtMost(trackCount - 1)
        val rec = records[targetIdx]
        val relNoPrefix = rec.relativePath.removePrefix("Music/").replace('/', '\\')
        when (i % 4) {
          0 -> append("../").append(rec.relativePath.removePrefix("Music/")).append(rec.displayName).append('\n')
          1 -> append(relNoPrefix).append(rec.displayName).append('\n')
          2 -> append("Music/").append(rec.relativePath.removePrefix("Music/")).append(rec.displayName).append('\n')
          else -> append("MissingFolder/nonexistent_track_").append(i).append(".flac\n")
        }
      }
    }
    val plRecord = MediaStorePlaylistFileRecord(
      id = "ms-file:bench.m3u8",
      uriString = "/storage/emulated/0/Music/Playlists/bench.m3u8",
      name = "bench.m3u8",
      format = "m3u8",
      folderPath = "/storage/emulated/0/Music/Playlists",
    )
    val gateway = object : MediaStoreGateway {
      override fun hasAudioReadPermission(): Boolean = true
      override fun queryAudioTracks(): List<MediaStoreAudioRecord> = records
      override fun queryPlaylists(): List<MediaStorePlaylistRecord> = emptyList()
      override fun queryPlaylistFiles(): List<MediaStorePlaylistFileRecord> = listOf(plRecord)
      override fun readTextFile(uriOrPath: String): String? =
        if (uriOrPath == plRecord.uriString) playlistContent else null
      override fun writeM3u8PlaylistFile(fileName: String, content: String): MediaStorePlaylistFileRecord? = null
    }
    val directDispatcher = object : CoroutineDispatcher() {
      override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }
    val extractor = AudioMetadataExtractor(
      probe = object : AudioMetadataProbe {
        override fun probe(uriString: String): ProbedAudioMetadata? = null
      },
      ioDispatcher = directDispatcher,
    )
    val repo = MediaStoreMusicSourceRepository(
      gateway = gateway,
      metadataExtractor = extractor,
      ioDispatcher = directDispatcher,
    )

    val warmup = if (fullMode) 5 else 1
    val rounds = if (fullMode) 5 else 2
    val iters = if (fullMode) 3 else 1

    val (medianNs, medianAlloc) = measureLoop(warmup, rounds, iters) {
      runBlocking {
        val resolved = repo.resolvePlaylistTracks(plRecord.id)
        blackhole = resolved.size.toDouble()
      }
    }
    return BenchmarkResult(
      id = "storage.ms_pl_resolve_500_ms",
      category = "Storage Cache & Indexing",
      value = medianNs / 1_000_000.0,
      unit = "ms/500",
      allocBytes = medianAlloc,
      lowerIsBetter = true,
      budget = 5_000.0,
      allocBudgetBytes = null,
      notes = "MediaStore resolvePlaylistTracks ($entryCount M3U entries against $trackCount tracks)",
    )
  }

  private fun benchmarkWszParseFull(
    fullMode: Boolean,
    zipBytes: ByteArray,
  ): BenchmarkResult {
    val warmup = if (fullMode) 200 else 10
    val rounds = if (fullMode) 7 else 3
    val iters = if (fullMode) 40 else 10
    val (medianNs, medianAlloc) = measureLoop(warmup, rounds, iters) {
      val archive = WszArchiveParser.parse(zipBytes)
      blackhole = (archive.entries.size + archive.sprites.size).toDouble()
    }
    return BenchmarkResult(
      id = "skin.wsz_parse_full_us",
      category = "Skin Parsing & Assets",
      value = medianNs / 1_000.0,
      unit = "us/wsz",
      allocBytes = medianAlloc,
      lowerIsBetter = true,
      budget = 50_000.0,
      allocBudgetBytes = null,
      notes = "WszArchiveParser.parse full augmented .wsz (manifest + 8 BMPs + 12 PNGs + 6 ignored)",
    )
  }

  private fun benchmarkWszPreviewHeaderParse(
    fullMode: Boolean,
    zipBytes: ByteArray,
  ): BenchmarkResult {
    val warmup = if (fullMode) 200 else 10
    val rounds = if (fullMode) 7 else 3
    val iters = if (fullMode) 40 else 10
    val (medianNs, medianAlloc) = measureLoop(warmup, rounds, iters) {
      // Pre-Cycle 6 baseline uses WszArchiveParser.parse(zipBytes); Cycle 6 switches to parseHeaderAndPreviewOnly.
      val archive = WszArchiveParser.parse(zipBytes)
      blackhole = (archive.entries.size + (archive.manifestRawBytes?.size ?: 0)).toDouble()
    }
    return BenchmarkResult(
      id = "skin.wsz_preview_header_us",
      category = "Skin Parsing & Assets",
      value = medianNs / 1_000.0,
      unit = "us/wsz",
      allocBytes = medianAlloc,
      lowerIsBetter = true,
      budget = 50_000.0,
      allocBudgetBytes = null,
      notes = "Skin browser preview header parse (full parse baseline -> preview-only in Cycle 6)",
    )
  }

  private fun benchmarkPlaylistM3u8Codec(
    fullMode: Boolean,
    trackCount: Int,
  ): BenchmarkResult {
    val codec = WinampPlaylistCodec()
    val tracks = (0 until trackCount).map { i ->
      AudioTrack(
        id = "pl-$i",
        uriString = if (i % 5 == 0) "" else "content://tree/music/Artist_${i / 20}/track_$i.flac",
        title = if (i % 15 == 0) "Song  #$i\r\nEdit" else "Song #$i",
        artist = "Artist ${i / 20}",
        fileName = "track_$i.flac",
        folderPath = if (i % 5 == 0) "Music\\Artist_${i / 20}" else "Music/Artist_${i / 20}",
        durationMs = 210_000L + (i % 100) * 1_000L,
      )
    }
    val warmup = if (fullMode) 60 else 4
    val rounds = if (fullMode) 5 else 2
    val iters = if (fullMode) 25 else 5
    val (medianNs, medianAlloc) = measureLoop(warmup, rounds, iters) {
      val text = codec.encodeM3u8(tracks)
      val parsed = codec.parseM3u(text)
      blackhole = parsed.size.toDouble()
    }
    return BenchmarkResult(
      id = "interop.m3u8_5k_us",
      category = "Interop & Parsers",
      value = medianNs / 1_000.0,
      unit = "us/5k",
      allocBytes = medianAlloc,
      lowerIsBetter = true,
      budget = 200_000.0,
      allocBudgetBytes = null,
      notes = "WinampPlaylistCodec encodeM3u8 + parseM3u round-trip ($trackCount tracks)",
    )
  }

  private fun benchmarkPlaylistPlsCodec(
    fullMode: Boolean,
    trackCount: Int,
  ): BenchmarkResult {
    val codec = WinampPlaylistCodec()
    val tracks = (0 until trackCount).map { i ->
      AudioTrack(
        id = "pls-$i",
        uriString = "content://tree/music/Album_${i / 16}/track_$i.mp3",
        title = if (i % 12 == 0) "Live  Track $i\nRemix" else "Live Track $i",
        artist = "Band ${i / 16}",
        fileName = "track_$i.mp3",
        folderPath = "Music/Album_${i / 16}",
        durationMs = 195_000L,
      )
    }
    val warmup = if (fullMode) 60 else 4
    val rounds = if (fullMode) 5 else 2
    val iters = if (fullMode) 25 else 5
    val (medianNs, medianAlloc) = measureLoop(warmup, rounds, iters) {
      val text = codec.encodePls(tracks)
      val parsed = codec.parsePls(text)
      blackhole = parsed.size.toDouble()
    }
    return BenchmarkResult(
      id = "interop.pls_5k_us",
      category = "Interop & Parsers",
      value = medianNs / 1_000.0,
      unit = "us/5k",
      allocBytes = medianAlloc,
      lowerIsBetter = true,
      budget = 300_000.0,
      allocBudgetBytes = null,
      notes = "WinampPlaylistCodec encodePls + parsePls round-trip ($trackCount tracks)",
    )
  }

  private fun benchmarkAutoEqMatcher200Rules(fullMode: Boolean): BenchmarkResult {
    val matcher = AutoEqMatcher()
    val rules = (0 until 200).map { i ->
      val pattern = when {
        i == 195 -> "Electronic/Daft Punk - Discovery"
        i % 4 == 0 -> "content://com.android.externalstorage.documents/tree/primary:Music/Rock/Band_$i"
        i % 4 == 1 -> "Genres\\Jazz\\Artist_$i\\Album_$i"
        i % 4 == 2 -> "Synthwave/Artist_$i"
        else -> "Random Track Title $i"
      }
      AutoEqRule(pattern = pattern, preset = ClassicWinampPresets.ALL[i % ClassicWinampPresets.ALL.size])
    }
    val matchTrack = AudioTrack(
      id = "aeq-1",
      uriString = "content://com.android.externalstorage.documents/tree/primary:Music/Electronic/Daft%20Punk%20-%20Discovery/01_one_more_time.flac",
      title = "One More Time",
      artist = "Daft Punk",
      album = "Discovery",
      fileName = "01_one_more_time.flac",
      folderPath = "Music/Electronic/Daft Punk - Discovery",
      durationMs = 320_000L,
    )
    val missTrack = matchTrack.copy(
      id = "aeq-miss",
      uriString = "file:///storage/emulated/0/Music/Ambient/Unknown/09_void.flac",
      title = "Void",
      folderPath = "Music/Ambient/Unknown",
      fileName = "09_void.flac",
    )

    val warmup = if (fullMode) 500 else 20
    val rounds = if (fullMode) 7 else 3
    val iters = if (fullMode) 150 else 20
    val (medianNs, medianAlloc) = measureLoop(warmup, rounds, iters) {
      val hit = matcher.resolveForTrack(matchTrack, rules, ClassicWinampPresets.ALL)
      val miss = matcher.resolveForTrack(missTrack, rules, ClassicWinampPresets.ALL)
      blackhole = ((hit?.name?.length ?: 0) + (miss?.name?.length ?: 0)).toDouble()
    }
    return BenchmarkResult(
      id = "interop.autoeq_200rules_us",
      category = "Interop & Parsers",
      value = medianNs / 1_000.0,
      unit = "us/lookup",
      allocBytes = medianAlloc,
      lowerIsBetter = true,
      budget = 25_000.0,
      allocBudgetBytes = null,
      notes = "AutoEqMatcher hit + miss lookup across 200 rules",
    )
  }

  private fun benchmarkAutoEqTxtCodecParse(fullMode: Boolean): BenchmarkResult {
    val profileTxt = buildString {
      append("Preamp: -6.2 dB\n")
      val freqs = doubleArrayOf(
        24.0, 42.0, 68.0, 105.0, 160.0, 250.0, 400.0, 630.0, 1000.0, 1500.0,
        2200.0, 3100.0, 4200.0, 5600.0, 7200.0, 8800.0, 10500.0, 12800.0, 15400.0, 18200.0,
      )
      for (i in freqs.indices) {
        val type = when (i) {
          0 -> "LSC"
          freqs.lastIndex -> "HSC"
          else -> "PK"
        }
        val gain = ((i % 7) - 3) * 1.4
        val q = 0.71 + (i % 5) * 0.45
        append(
          String.format(
            Locale.US,
            "Filter %d: ON %s Fc %.1f Hz Gain %.1f dB Q %.2f\n",
            i + 1,
            type,
            freqs[i],
            gain,
            q,
          ),
        )
      }
    }
    val warmup = if (fullMode) 500 else 20
    val rounds = if (fullMode) 7 else 3
    val iters = if (fullMode) 150 else 20
    val (medianNs, medianAlloc) = measureLoop(warmup, rounds, iters) {
      val parsed = AutoEqTxtCodec.parse(profileTxt, "Sennheiser HD 650 Harman Target")!!
      blackhole = parsed.bands.size.toDouble() + parsed.preampDb
    }
    return BenchmarkResult(
      id = "interop.autoeq_txt_parse_us",
      category = "Interop & Parsers",
      value = medianNs / 1_000.0,
      unit = "us/parse",
      allocBytes = medianAlloc,
      lowerIsBetter = true,
      budget = 30_000.0,
      allocBudgetBytes = null,
      notes = "AutoEqTxtCodec.parse + 200-bin headroom sweep (20 PEQ bands)",
    )
  }

  private fun benchmarkQueueSort(
    fullMode: Boolean,
    trackCount: Int,
  ): BenchmarkResult {
    val shuffledTracks = (0 until trackCount)
      .map { i -> testTrack("q-%05d".format(Locale.US, i), 180_000L) }
      .shuffled(Random(42))

    val warmup = if (fullMode) 20 else 2
    val rounds = if (fullMode) 5 else 2
    val iters = if (fullMode) 10 else 2

    return withBenchmarkController("bench_q_sort.preferences_pb") { controller ->
      val (medianNs, medianAlloc) = measureSetupAndBlock(
        warmupIters = warmup,
        rounds = rounds,
        itersPerRound = iters,
        setup = { controller.replaceQueue(shuffledTracks, startIndex = 123.coerceAtMost(trackCount - 1), autoPlay = false) },
        block = {
          controller.sortQueue(PlaylistSortOrder.TITLE)
          blackhole = controller.playbackState.value.currentIndex.toDouble()
        },
      )
      BenchmarkResult(
        id = "queue.sort_5k_ms",
        category = "Large Queue Operations",
        value = medianNs / 1_000_000.0,
        unit = "ms/5k",
        allocBytes = medianAlloc,
        lowerIsBetter = true,
        budget = 500.0,
        allocBudgetBytes = null,
        notes = "Media3AudioEngineController.sortQueue(TITLE) on $trackCount shuffled tracks",
      )
    }
  }

  private fun benchmarkQueueRandomize(
    fullMode: Boolean,
    trackCount: Int,
  ): BenchmarkResult {
    val orderedTracks = (0 until trackCount).map { i -> testTrack("r-%05d".format(Locale.US, i), 180_000L) }
    val warmup = if (fullMode) 20 else 2
    val rounds = if (fullMode) 5 else 2
    val iters = if (fullMode) 10 else 2

    return withBenchmarkController("bench_q_rand.preferences_pb") { controller ->
      val (medianNs, medianAlloc) = measureSetupAndBlock(
        warmupIters = warmup,
        rounds = rounds,
        itersPerRound = iters,
        setup = { controller.replaceQueue(orderedTracks, startIndex = (trackCount / 4), autoPlay = false) },
        block = {
          controller.randomizeQueue()
          blackhole = controller.playbackState.value.queue.size.toDouble()
        },
      )
      BenchmarkResult(
        id = "queue.randomize_5k_ms",
        category = "Large Queue Operations",
        value = medianNs / 1_000_000.0,
        unit = "ms/5k",
        allocBytes = medianAlloc,
        lowerIsBetter = true,
        budget = 200.0,
        allocBudgetBytes = null,
        notes = "Media3AudioEngineController.randomizeQueue() on $trackCount tracks",
      )
    }
  }

  private fun benchmarkQueueCrop(
    fullMode: Boolean,
    trackCount: Int,
  ): BenchmarkResult {
    val orderedTracks = (0 until trackCount).map { i -> testTrack("c-%05d".format(Locale.US, i), 180_000L) }
    val keepSet = (0 until trackCount step 2).toHashSet()
    val warmup = if (fullMode) 20 else 2
    val rounds = if (fullMode) 5 else 2
    val iters = if (fullMode) 10 else 2

    return withBenchmarkController("bench_q_crop.preferences_pb") { controller ->
      val (medianNs, medianAlloc) = measureSetupAndBlock(
        warmupIters = warmup,
        rounds = rounds,
        itersPerRound = iters,
        setup = { controller.replaceQueue(orderedTracks, startIndex = 10.coerceAtMost(trackCount - 1), autoPlay = false) },
        block = {
          controller.cropIndices(keepSet)
          blackhole = controller.playbackState.value.queue.size.toDouble()
        },
      )
      BenchmarkResult(
        id = "queue.crop_5k_ms",
        category = "Large Queue Operations",
        value = medianNs / 1_000_000.0,
        unit = "ms/5k",
        allocBytes = medianAlloc,
        lowerIsBetter = true,
        budget = 200.0,
        allocBudgetBytes = null,
        notes = "Media3AudioEngineController.cropIndices(half) on $trackCount tracks",
      )
    }
  }

  private fun withBenchmarkController(
    prefName: String,
    run: (Media3AudioEngineController) -> BenchmarkResult,
  ): BenchmarkResult = runBlocking {
    val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val ctrlScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val prefFile = File(tempFolder.root, prefName)
    prefFile.delete()
    val dataStore = PreferenceDataStoreFactory.create(
      corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
      scope = dataScope,
      produceFile = { prefFile },
    )
    val controller = Media3AudioEngineController(
      gateway = CountingGateway(),
      preferencesStore = DspPreferencesStore(dataStore),
      scope = ctrlScope,
      random = Random(1337),
    )
    try {
      controller.awaitInitialHydration()
      run(controller)
    } finally {
      controller.close()
      ctrlScope.cancel()
      dataScope.cancel()
    }
  }

  private fun buildMediaStoreRecords(trackCount: Int): List<MediaStoreAudioRecord> {
    val artists = 20
    val albumsPerArtist = 20 // 400 nested Artist/Album folders
    return List(trackCount) { i ->
      val folderNum = i % (artists * albumsPerArtist)
      val artistIdx = folderNum / albumsPerArtist
      val albumIdx = folderNum % albumsPerArtist
      val relPath = "Music/Artist_%02d/Album_%02d/".format(Locale.US, artistIdx, albumIdx)
      MediaStoreAudioRecord(
        mediaId = i.toLong() + 1L,
        contentUriString = "content://media/external/audio/media/${i + 1}",
        displayName = "%02d_track_%05d.flac".format(Locale.US, (i % 25) + 1, i),
        title = "Track $i",
        artist = "Artist $artistIdx",
        album = "Album $albumIdx",
        durationMs = 180_000L,
        relativePath = relPath,
        dataPath = "/storage/emulated/0/${relPath}%02d_track_%05d.flac".format(Locale.US, (i % 25) + 1, i),
        mimeType = "audio/flac",
      )
    }
  }

  private fun buildBenchmarkWszArchiveBytes(): ByteArray {
    val rng = Random(77)
    fun pseudoBytes(len: Int) = ByteArray(len).also { rng.nextBytes(it) }
    val manifest = """
      {
        "schemaVersion": 1,
        "id": "bench:amber_rack",
        "name": "Amber Hi-Fi Bench",
        "author": "DroidAmp Bench",
        "inheritLegacyBmpSprites": true,
        "sprites": {
          "deckHeader": "sprites/header_deck.png",
          "eqHeader": "sprites/header_eq.png",
          "playNormal": "sprites/btn_play.png"
        }
      }
    """.trimIndent().toByteArray(Charsets.UTF_8)
    val viscolor = (0..23).joinToString("\n") { i -> "${(i * 10) % 256},${(i * 20) % 256},220" }.toByteArray()
    val pledit = "[Text]\nNormal=#00FF66\nCurrent=#FFFFFF\nNormalBG=#08100C\nSelectedBG=#143326\n".toByteArray()
    val classicNames = listOf(
      "MySkin/main.bmp" to 20_480,
      "MySkin/titlebar.bmp" to 8_192,
      "MySkin/cbuttons.bmp" to 8_192,
      "MySkin/nums_ex.bmp" to 4_096,
      "MySkin/volume.bmp" to 20_480,
      "MySkin/posbar.bmp" to 6_144,
      "MySkin/eqmain.bmp" to 32_768,
      "MySkin/pledit.bmp" to 16_384,
    )
    val out = ByteArrayOutputStream(256 * 1024)
    ZipOutputStream(out).use { zos ->
      zos.putNextEntry(ZipEntry("MySkin/droidamp.json")); zos.write(manifest); zos.closeEntry()
      zos.putNextEntry(ZipEntry("MySkin/viscolor.txt")); zos.write(viscolor); zos.closeEntry()
      zos.putNextEntry(ZipEntry("MySkin/pledit.txt")); zos.write(pledit); zos.closeEntry()
      for ((name, size) in classicNames) {
        zos.putNextEntry(ZipEntry(name)); zos.write(pseudoBytes(size)); zos.closeEntry()
      }
      for (s in 0 until 12) {
        zos.putNextEntry(ZipEntry("MySkin/sprites/sprite_$s.png"))
        zos.write(pseudoBytes(8_192))
        zos.closeEntry()
      }
      val ignored = listOf("MySkin/readme.txt", "MySkin/whatsnew.txt", "__MACOSX/._main.bmp", "MySkin/mb.bmp", "MySkin/docs/guide.html", "MySkin/preview.jpg")
      for (junk in ignored) {
        zos.putNextEntry(ZipEntry(junk)); zos.write(pseudoBytes(2_048)); zos.closeEntry()
      }
    }
    return out.toByteArray()
  }

  private inline fun measureSetupAndBlock(
    warmupIters: Int,
    rounds: Int,
    itersPerRound: Int,
    setup: () -> Unit,
    block: () -> Unit,
  ): Pair<Double, Long> {
    for (i in 0 until warmupIters) {
      setup()
      block()
    }
    val roundNsPerOp = DoubleArray(rounds)
    val roundAllocPerOp = LongArray(rounds)
    for (r in 0 until rounds) {
      var totalNs = 0L
      var totalAlloc = 0L
      var hasAlloc = true
      for (i in 0 until itersPerRound) {
        setup()
        val a0 = currentThreadAllocatedBytes()
        val t0 = System.nanoTime()
        block()
        val t1 = System.nanoTime()
        val a1 = currentThreadAllocatedBytes()
        totalNs += (t1 - t0)
        if (a0 >= 0L && a1 >= a0) {
          totalAlloc += (a1 - a0)
        } else {
          hasAlloc = false
        }
      }
      roundNsPerOp[r] = totalNs.toDouble() / itersPerRound.toDouble()
      roundAllocPerOp[r] = if (hasAlloc) totalAlloc / itersPerRound.toLong() else -1L
    }
    roundNsPerOp.sort()
    roundAllocPerOp.sort()
    return roundNsPerOp[rounds / 2] to roundAllocPerOp[rounds / 2]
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
