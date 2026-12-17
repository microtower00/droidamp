package com.droidamp.player.audio.service

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.domain.contract.PlaybackRecoveryNotice
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ChannelMode
import com.droidamp.player.domain.model.ClassicWinampPresets
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.domain.model.PlaylistSortOrder
import com.droidamp.player.domain.model.RepeatMode
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.domain.model.TimeDisplayMode
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.domain.model.VisualizerMode
import com.droidamp.player.domain.model.WinampEqSpec
import com.droidamp.player.storage.AppPreferences
import com.droidamp.player.storage.AudioBufferMode
import com.droidamp.player.storage.StartupVolumeMode
import com.droidamp.player.storage.VolumeKeyMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

@OptIn(ExperimentalCoroutinesApi::class)
class Media3AudioEngineControllerTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  private class FakeAudioEngineGateway(
    val dspChain: DroidAmpDspChain = DroidAmpDspChain(),
    override val managesPlaylistTransitions: Boolean = false,
  ) : AudioEngineGateway {
    var gatewayListener: AudioEngineGateway.Listener? = null
    var queue: List<AudioTrack> = emptyList()
    var currentIndex: Int = -1
    var positionMs: Long = 0L
    var durationMs: Long = 0L
    var isPlaying: Boolean = false
    var currentRepeatMode: RepeatMode = RepeatMode.OFF
    var currentShuffleEnabled: Boolean = false
    var lastAppliedDspSettings: DspSettings = DspSettings()
    var lastAppliedEq: EqualizerState = EqualizerState()
    var lastAppliedVolume: Int = PlaybackState.DEFAULT_COLD_LAUNCH_VOLUME
    var lastAppliedBalance: Int = 0
    var lastAppliedReplayGain: ReplayGainMetadata = ReplayGainMetadata.EMPTY
    var cancelCrossfadeCount = 0
    var setQueueCount = 0
    var syncQueueCount = 0
    var selectTrackCount = 0
    var seekToCount = 0
    var handleAudioBecomingNoisyEnabled = true
    var lastLowLatencyAudioBuffer: Boolean? = null
    var lastVisualizerConfig: Pair<VisualizerMode, Boolean>? = null
    var readVisualizerFrameCount = 0
    var crossfadeTickCount = 0

    override fun setListener(listener: AudioEngineGateway.Listener?) {
      this.gatewayListener = listener
    }

    override fun setQueue(
      tracks: List<AudioTrack>,
      startIndex: Int,
      playWhenReady: Boolean,
    ) {
      setQueueCount++
      queue = tracks
      currentIndex = if (tracks.isEmpty()) -1 else startIndex.coerceIn(0, tracks.lastIndex)
      positionMs = 0L
      durationMs = tracks.getOrNull(currentIndex)?.durationMs ?: 0L
      isPlaying = playWhenReady && tracks.isNotEmpty()
    }

    override fun syncQueueWithoutInterrupting(
      tracks: List<AudioTrack>,
      currentIndex: Int,
    ) {
      syncQueueCount++
      queue = tracks
      this.currentIndex = currentIndex
    }

    override fun selectTrackAt(
      index: Int,
      playWhenReady: Boolean,
    ) {
      selectTrackCount++
      currentIndex = index
      positionMs = 0L
      durationMs = queue.getOrNull(index)?.durationMs ?: 0L
      isPlaying = playWhenReady
    }

    override fun play() {
      isPlaying = queue.isNotEmpty()
    }

    override fun pause() {
      isPlaying = false
    }

    override fun stop() {
      isPlaying = false
      positionMs = 0L
    }

    override fun seekTo(positionMs: Long) {
      seekToCount++
      this.positionMs = positionMs
    }

    override fun setRepeatMode(mode: RepeatMode) {
      currentRepeatMode = mode
    }

    override fun setShuffleEnabled(enabled: Boolean) {
      currentShuffleEnabled = enabled
    }

    override fun applyDspSettings(settings: DspSettings) {
      lastAppliedDspSettings = settings
      dspChain.applyDspSettings(settings)
    }

    override fun applyEqualizerState(state: EqualizerState) {
      lastAppliedEq = state
      dspChain.applyEqualizerState(state)
    }

    override fun applyVolume(volume0To255: Int) {
      lastAppliedVolume = volume0To255
      dspChain.setVolume(volume0To255)
    }

    override fun applyBalance(balanceMinus127To127: Int) {
      lastAppliedBalance = balanceMinus127To127
      dspChain.setBalance(balanceMinus127To127)
    }

    override fun applyReplayGainMetadata(metadata: ReplayGainMetadata) {
      lastAppliedReplayGain = metadata
      dspChain.setReplayGainMetadata(metadata)
    }

    override fun readVisualizerFrame(isPlaying: Boolean): VisualizerFrame {
      readVisualizerFrameCount++
      return dspChain.readVisualizerFrame(isPlaying)
    }

    override fun applyVisualizerConfig(
      mode: VisualizerMode,
      capturePcm: Boolean,
    ) {
      lastVisualizerConfig = mode to capturePcm
      dspChain.setVisualizerConfig(mode, capturePcm)
    }

    override fun resetVisualizer() {
      dspChain.resetVisualizer()
    }

    override fun currentPositionMs(): Long = positionMs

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

    override fun cancelCrossfade() {
      cancelCrossfadeCount++
    }

    override fun setHandleAudioBecomingNoisy(enabled: Boolean) {
      handleAudioBecomingNoisyEnabled = enabled
    }

    override fun setLowLatencyAudioBuffer(enabled: Boolean) {
      lastLowLatencyAudioBuffer = enabled
    }
  }

  private class FakeSystemAudioBridge(
    override val supportsSystemVolumeSync: Boolean = true,
    initialStreamVolume: Int = 180,
  ) : SystemAudioBridge {
    var streamVolume: Int = initialStreamVolume
    val setStreamCalls = mutableListOf<Int>()
    var volumeListener: ((Int) -> Unit)? = null
    var routeListener: SystemAudioBridge.OutputRouteListener? = null

    override fun getStreamVolume0To255(): Int = streamVolume

    override fun setStreamVolume0To255(volume0To255: Int) {
      streamVolume = volume0To255.coerceIn(PlaybackState.MIN_VOLUME, PlaybackState.MAX_VOLUME)
      setStreamCalls += streamVolume
    }

    override fun setVolumeChangeListener(listener: ((Int) -> Unit)?) {
      volumeListener = listener
    }

    override fun setOutputRouteListener(listener: SystemAudioBridge.OutputRouteListener?) {
      routeListener = listener
    }

    override fun release() = Unit

    fun emitExternalVolumeChange(volume0To255: Int) {
      streamVolume = volume0To255.coerceIn(PlaybackState.MIN_VOLUME, PlaybackState.MAX_VOLUME)
      volumeListener?.invoke(streamVolume)
    }
  }

  private fun track(
    id: String,
    title: String = "Title $id",
    artist: String = "Artist $id",
    fileName: String = "$id.mp3",
    folderPath: String = "/music",
    durationMs: Long = 180_000L,
  ) = AudioTrack(
    id = id,
    uriString = "file://$folderPath/$fileName",
    title = title,
    artist = artist,
    album = "Album",
    fileName = fileName,
    folderPath = folderPath,
    durationMs = durationMs,
  )

  private fun createPreferencesStore(
    file: File,
    scope: kotlinx.coroutines.CoroutineScope,
  ): DspPreferencesStore {
    val dataStore =
      PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        scope = scope,
        produceFile = { file },
      )
    return DspPreferencesStore(dataStore)
  }

  @Test
  fun coldLaunch_resetsPersistedVolumeTo204WhenStopped_evenWithAsyncHydrationRace() = runTest {
    val file = File(tempFolder.root, "race.preferences_pb")
    val preScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val preStore = createPreferencesStore(file, preScope)
    preStore.saveVolume(40)
    preStore.saveBalance(-30)
    preScope.coroutineContext.job.cancelAndJoin()

    // Wrap DataStore so initial emission is delayed until after applyColdLaunchVolumeResetIfStopped(204)
    val realDataStore =
      PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        scope = backgroundScope,
        produceFile = { file },
      )
    val gate = CompletableDeferred<Unit>()
    val delayedDataStore =
      object : DataStore<Preferences> {
        override val data: Flow<Preferences> =
          flow {
            gate.await()
            realDataStore.data.collect { emit(it) }
          }

        override suspend fun updateData(
          transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = realDataStore.updateData(transform)
      }

    val gateway = FakeAudioEngineGateway()
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = DspPreferencesStore(delayedDataStore),
        scope = backgroundScope,
      )

    // Synchronous ViewModel.init cold-launch reset BEFORE DataStore finishes hydrating!
    controller.applyColdLaunchVolumeResetIfStopped(PlaybackState.DEFAULT_COLD_LAUNCH_VOLUME)
    assertEquals(204, controller.playbackState.value.volume)
    assertEquals(204, gateway.lastAppliedVolume)

    // Now unblock DataStore hydration (which holds stale volume=40, balance=-30)
    gate.complete(Unit)
    controller.awaitInitialHydration()
    advanceUntilIdle()

    // Volume MUST stay 204 (not overwritten by 40!), while balance -30 IS hydrated
    assertEquals(204, controller.playbackState.value.volume)
    assertEquals(-30, controller.playbackState.value.balance)
    assertEquals(204, gateway.lastAppliedVolume)
    assertEquals(-30, gateway.lastAppliedBalance)
    assertEquals(204, DspPreferencesStore(realDataStore).loadSnapshot().volume)

    controller.close()
  }

  @Test
  fun coldLaunch_preservesVolumeWhenPlayingOrPaused_andResetsOnlyOnce() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "once.preferences_pb"), backgroundScope)
    store.saveVolume(40)

    // 1. Fresh controller where persisted volume starts at 40 -> cold-launch reset -> 204
    val gateway2 = FakeAudioEngineGateway()
    val controller2 = Media3AudioEngineController(gateway2, store, backgroundScope)
    controller2.awaitInitialHydration()
    advanceUntilIdle()
    assertEquals(40, controller2.playbackState.value.volume)

    controller2.applyColdLaunchVolumeResetIfStopped(204)
    assertEquals(204, controller2.playbackState.value.volume)

    // User lowers volume to 90 while STOPPED -> second call in same cold launch is a no-op
    controller2.setVolume(90)
    controller2.applyColdLaunchVolumeResetIfStopped(204)
    assertEquals(90, controller2.playbackState.value.volume)
    controller2.close()

    // 2. When PLAYING or PAUSED, applyColdLaunchVolumeResetIfStopped must NEVER reset volume
    val gateway3 = FakeAudioEngineGateway()
    val controller3 = Media3AudioEngineController(gateway3, store, backgroundScope)
    controller3.awaitInitialHydration()
    advanceUntilIdle()
    controller3.replaceQueue(listOf(track("a"), track("b")), startIndex = 0, autoPlay = true)
    controller3.setVolume(35)
    assertEquals(PlaybackStatus.PLAYING, controller3.playbackState.value.status)

    controller3.applyColdLaunchVolumeResetIfStopped(204)
    assertEquals(35, controller3.playbackState.value.volume)

    controller3.pause()
    assertEquals(PlaybackStatus.PAUSED, controller3.playbackState.value.status)
    controller3.applyColdLaunchVolumeResetIfStopped(204)
    assertEquals(35, controller3.playbackState.value.volume)
    controller3.close()
  }

  @Test
  fun transport_previousThreeSecondThreshold_nextWrapShuffle_andNaturalEndRepeatModes() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "transport.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    val tracks = listOf(track("t0"), track("t1"), track("t2"))
    controller.replaceQueue(tracks, startIndex = 0, autoPlay = true)

    // > 3_000L -> previous() seeks to 0L on current track
    gateway.positionMs = 4_200L
    controller.previous()
    assertEquals(0, controller.playbackState.value.currentIndex)
    assertEquals(0L, controller.playbackState.value.positionMs)
    assertEquals(0L, gateway.positionMs)

    // <= 3_000L at index 0 -> wraps to lastIndex (2)
    gateway.positionMs = 1_500L
    controller.previous()
    assertEquals(2, controller.playbackState.value.currentIndex)

    // Manual next() at lastIndex wraps to 0 even when RepeatMode.OFF
    assertEquals(RepeatMode.OFF, controller.playbackState.value.repeatMode)
    controller.next()
    assertEquals(0, controller.playbackState.value.currentIndex)

    // Shuffle next() always picks index != currentIndex when size > 1
    controller.toggleShuffle()
    assertTrue(controller.playbackState.value.shuffle)
    val before = controller.playbackState.value.currentIndex
    controller.next()
    assertNotEquals(before, controller.playbackState.value.currentIndex)
    controller.toggleShuffle()

    // Natural track end under RepeatMode.ONE -> stays at index, resets position to 0
    controller.playTrackAt(1)
    gateway.positionMs = 50_000L
    controller.cycleRepeatMode() // OFF -> ALL
    controller.cycleRepeatMode() // ALL -> ONE
    assertEquals(RepeatMode.ONE, controller.playbackState.value.repeatMode)
    gateway.gatewayListener?.onPlaybackStatusChanged(isPlaying = false, isEnded = true)
    assertEquals(1, controller.playbackState.value.currentIndex)
    assertEquals(0L, controller.playbackState.value.positionMs)
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)

    // Natural track end under RepeatMode.ALL at lastIndex -> wraps to 0
    controller.cycleRepeatMode() // ONE -> OFF
    controller.cycleRepeatMode() // OFF -> ALL
    controller.playTrackAt(2)
    gateway.gatewayListener?.onPlaybackStatusChanged(isPlaying = false, isEnded = true)
    assertEquals(0, controller.playbackState.value.currentIndex)
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)

    // Natural track end under RepeatMode.OFF at lastIndex -> stops
    controller.cycleRepeatMode() // ALL -> ONE
    controller.cycleRepeatMode() // ONE -> OFF
    controller.playTrackAt(2)
    gateway.gatewayListener?.onPlaybackStatusChanged(isPlaying = false, isEnded = true)
    assertEquals(PlaybackStatus.STOPPED, controller.playbackState.value.status)
    assertEquals(0L, controller.playbackState.value.positionMs)

    controller.close()
  }

  @Test
  fun queueOperations_preservePlayingTrackIdentity_andSyncGatewayWithoutGlitch() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "queue.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    val a = track("a", title = "Charlie", artist = "Artist", fileName = "03_c.mp3", folderPath = "/z")
    val b = track("b", title = "Alpha", artist = "Artist", fileName = "01_a.mp3", folderPath = "/a")
    val c = track("c", title = "Bravo", artist = "Artist", fileName = "02_b.mp3", folderPath = "/m")
    controller.replaceQueue(listOf(a, b, c), startIndex = 1, autoPlay = true) // playing "b"

    val d = track("d", title = "Delta", artist = "Artist", fileName = "04_d.mp3", folderPath = "/d")
    controller.enqueueTracks(listOf(d))
    assertEquals(listOf("a", "b", "c", "d"), controller.playbackState.value.queue.map { it.id })
    assertEquals(1, controller.playbackState.value.currentIndex)

    // Move track 0 -> 2: "b" shifts from index 1 -> 0
    controller.moveTrack(0, 2)
    assertEquals("b", controller.playbackState.value.currentTrack?.id)
    assertEquals(0, controller.playbackState.value.currentIndex)

    // Sort by TITLE -> Alpha (b), Bravo (c), Charlie (a), Delta (d)
    controller.sortQueue(PlaylistSortOrder.TITLE)
    assertEquals(listOf("b", "c", "a", "d"), controller.playbackState.value.queue.map { it.id })
    assertEquals("b", controller.playbackState.value.currentTrack?.id)
    assertEquals(0, controller.playbackState.value.currentIndex)

    // Reverse -> d, a, c, b
    controller.reverseQueue()
    assertEquals(listOf("d", "a", "c", "b"), controller.playbackState.value.queue.map { it.id })
    assertEquals("b", controller.playbackState.value.currentTrack?.id)
    assertEquals(3, controller.playbackState.value.currentIndex)

    // Remove index 0 ("d") -> "b" stays playing at index 2
    controller.removeIndices(setOf(0))
    assertEquals(listOf("a", "c", "b"), controller.playbackState.value.queue.map { it.id })
    assertEquals("b", controller.playbackState.value.currentTrack?.id)
    assertEquals(2, controller.playbackState.value.currentIndex)

    // Crop to indices {1, 2} -> c, b
    controller.cropIndices(setOf(1, 2))
    assertEquals(listOf("c", "b"), controller.playbackState.value.queue.map { it.id })
    assertEquals("b", controller.playbackState.value.currentTrack?.id)
    assertEquals(1, controller.playbackState.value.currentIndex)

    // Randomize keeps current track anchored at index 0 and preserves identity
    controller.randomizeQueue()
    assertEquals("b", controller.playbackState.value.currentTrack?.id)
    assertEquals(0, controller.playbackState.value.currentIndex)
    assertEquals("b", controller.playbackState.value.queue.first().id)

    // Clear stops and empties queue
    controller.clearQueue()
    assertTrue(controller.playbackState.value.queue.isEmpty())
    assertEquals(-1, controller.playbackState.value.currentIndex)
    assertEquals(PlaybackStatus.STOPPED, controller.playbackState.value.status)

    controller.close()
  }

  @Test
  fun replayGainAndFormatUpdates_propagateToDspChainAndCurrentTrack() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "rg.preferences_pb"), backgroundScope)
    val chain = DroidAmpDspChain()
    val gateway = FakeAudioEngineGateway(chain)
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    val t0 = track("t0")
    val t1 = track("t1")
    controller.replaceQueue(listOf(t0, t1), startIndex = 0, autoPlay = true)

    controller.setDspSettings(
      DspSettings(
        gaplessEnabled = true,
        crossfadeSeconds = 3,
        replayGainMode = ReplayGainMode.TRACK,
        replayGainPreampDb = 0f,
      ),
    )

    // Parsed tags from Media3 Metadata update ReplayGainProcessor gain (-6 dB -> ~0.501)
    gateway.gatewayListener?.onReplayGainMetadataParsed(
      trackId = "t0",
      metadata = ReplayGainMetadata(trackGainDb = -6.0f, trackPeak = 0.8f),
    )
    assertEquals(0.501187f, chain.replayGainProcessor.currentEffectiveGain(), 0.01f)

    // Explicit setReplayGainMetadata override for active track updates gain immediately
    controller.setReplayGainMetadata(
      trackId = "t0",
      trackGainDb = -12.0f,
      trackPeak = 0.5f,
      albumGainDb = null,
      albumPeak = null,
    )
    assertEquals(0.251188f, chain.replayGainProcessor.currentEffectiveGain(), 0.01f)

    // Transition to untagged t1 clears t0's -12 dB gain and applies default -4.0 dB untagged preamp (~0.631)
    controller.next()
    assertEquals(0.630957f, chain.replayGainProcessor.currentEffectiveGain(), 0.001f)

    // Live decoded Format updates current track telemetry
    gateway.gatewayListener?.onAudioFormatUpdated(
      bitrateKbps = 984,
      sampleRateHz = 96_000,
      channelMode = ChannelMode.MONO,
      durationMs = 245_000L,
    )
    val updated = controller.playbackState.value.currentTrack!!
    assertEquals(984, updated.bitrateKbps)
    assertEquals(96_000, updated.sampleRateHz)
    assertEquals(96, updated.sampleRateKhz)
    assertEquals(ChannelMode.MONO, updated.channelMode)
    assertEquals(245_000L, updated.durationMs)

    controller.close()
  }

  @Test
  @androidx.annotation.OptIn(UnstableApi::class)
  fun visualizer60fpsPolling_emitsLiveSpectrumAndAutoParksToSilentOnPause() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "vis.preferences_pb"), backgroundScope)
    val chain = DroidAmpDspChain()
    val gateway = FakeAudioEngineGateway(chain)
    // Pass foreground TestScope (`this`) to prove polling auto-parks cleanly on pause without hanging!
    val controller = Media3AudioEngineController(gateway, store, this)
    controller.awaitInitialHydration()
    advanceUntilIdle()

    // Configure VisualizerTapProcessor with 1kHz PCM_16BIT sine wave
    chain.visualizerTapProcessor.configure(
      AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT),
    )
    chain.visualizerTapProcessor.flush(AudioProcessor.StreamMetadata.DEFAULT)
    val pcmBuffer = ByteBuffer.allocateDirect(2048 * 4).order(ByteOrder.nativeOrder())
    for (i in 0 until 2048) {
      val s = (sin(2.0 * PI * 1000.0 * i / 44_100.0) * 24_000.0).roundToInt().toShort()
      pcmBuffer.putShort(s)
      pcmBuffer.putShort(s)
    }
    pcmBuffer.flip()
    chain.visualizerTapProcessor.queueInput(pcmBuffer)

    controller.replaceQueue(listOf(track("vis")), startIndex = 0, autoPlay = true)
    advanceTimeBy(32L)
    runCurrent()

    val liveFrame = controller.visualizerFrame.value
    assertTrue(liveFrame.spectrumBars.any { it > 0.05f })
    assertTrue(liveFrame.waveform.any { it != 0f })

    // Pausing decays smoothly down to SILENT and auto-parks polling job so advanceUntilIdle() terminates!
    controller.pause()
    advanceUntilIdle()
    assertEquals(VisualizerFrame.SILENT, controller.visualizerFrame.value)

    // Cycling VisualizerMode reaches VU_TRUE_PEAK then OFF and clears visualizer immediately
    controller.play()
    advanceTimeBy(32L)
    runCurrent()
    controller.cycleVisualizerMode() // SPECTRUM -> OSCILLOSCOPE
    assertEquals(VisualizerMode.OSCILLOSCOPE, controller.playbackState.value.visualizerMode)
    controller.cycleVisualizerMode() // OSCILLOSCOPE -> VU_TRUE_PEAK
    assertEquals(VisualizerMode.VU_TRUE_PEAK, controller.playbackState.value.visualizerMode)
    controller.cycleVisualizerMode() // VU_TRUE_PEAK -> OFF
    assertEquals(VisualizerMode.OFF, controller.playbackState.value.visualizerMode)
    assertEquals(VisualizerFrame.SILENT, controller.visualizerFrame.value)

    controller.close()
    advanceUntilIdle()
  }

  @Test
  fun eqAndServiceSnapshotRecovery_updateDspChainAndPreservePlayingVolume() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "eq.preferences_pb"), backgroundScope)
    val chain = DroidAmpDspChain()
    val gateway = FakeAudioEngineGateway(chain)
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    controller.applyEqPreset(ClassicWinampPresets.ROCK)
    assertEquals("ROCK", controller.playbackState.value.equalizer.activePresetName)
    assertEquals(ClassicWinampPresets.ROCK.bandsDb, gateway.lastAppliedEq.bandsDb)

    controller.setEqBandDb(0, 20f) // clamped to 12f
    assertEquals(WinampEqSpec.MAX_DB, controller.playbackState.value.equalizer.bandsDb[0], 0.001f)
    assertEquals("CUSTOM", controller.playbackState.value.equalizer.activePresetName)

    // Simulate reconnecting to an already-PLAYING DroidAmpPlaybackService at volume 35
    gateway.gatewayListener?.onServiceSnapshotRecovered(
      ServiceRuntimeSnapshot(
        status = PlaybackStatus.PLAYING,
        queue = listOf(track("live")),
        currentIndex = 0,
        positionMs = 12_000L,
        volume = 35,
        balance = 15,
        shuffle = true,
        repeatMode = RepeatMode.ALL,
        equalizer = EqualizerState(activePresetName = "POP"),
        dspSettings = DspSettings(crossfadeSeconds = 5),
      ),
    )
    controller.applyColdLaunchVolumeResetIfStopped(204)
    assertEquals(35, controller.playbackState.value.volume)
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)
    assertEquals(5, controller.dspSettings.value.crossfadeSeconds)

    controller.close()
  }

  @Test
  fun naturalTrackEnd_repeatOffWithManagedPlaylistTransitionsStopsEvenBeforeLastIndex() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "managed_end.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway(managesPlaylistTransitions = true)
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    controller.replaceQueue(listOf(track("t0"), track("t1"), track("t2")), startIndex = 0, autoPlay = true)
    controller.toggleShuffle()
    assertEquals(RepeatMode.OFF, controller.playbackState.value.repeatMode)
    assertTrue(controller.playbackState.value.shuffle)

    // When ExoPlayer finishes the final shuffled track (e.g. index 0 < lastIndex), controller must STOP, not loop.
    gateway.gatewayListener?.onPlaybackStatusChanged(isPlaying = false, isEnded = true)

    assertEquals(PlaybackStatus.STOPPED, controller.playbackState.value.status)
    assertEquals(0L, controller.playbackState.value.positionMs)
    assertEquals(0, gateway.selectTrackCount)

    controller.close()
  }

  @Test
  fun seekTo_emptyQueueIsNoOp() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "empty_seek.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    assertTrue(controller.playbackState.value.queue.isEmpty())
    controller.seekTo(15_000L)

    assertEquals(0L, controller.playbackState.value.positionMs)
    assertEquals(0, gateway.seekToCount)
    assertEquals(0, gateway.cancelCrossfadeCount)

    controller.close()
  }

  @Test
  fun volumeKeyMode_syncSystem_keepsPcmUnityAndBidirectionallyMirrorsWithEchoGuard() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "sync_system.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val bridge = FakeSystemAudioBridge(supportsSystemVolumeSync = true, initialStreamVolume = 175)
    var nowMs = 1_000L
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = store,
        scope = backgroundScope,
        systemAudioBridge = bridge,
        nowMsProvider = { nowMs },
      )
    advanceUntilIdle()

    // SYNC_SYSTEM starts mirrored to stream volume while keeping PCM DSP at unity (255).
    assertEquals(175, controller.playbackState.value.volume)
    assertEquals(PlaybackState.MAX_VOLUME, gateway.lastAppliedVolume)

    // Slider move writes to system stream while leaving PCM DSP at unity.
    controller.setVolume(140)
    assertEquals(140, controller.playbackState.value.volume)
    assertEquals(listOf(140), bridge.setStreamCalls)
    assertEquals(PlaybackState.MAX_VOLUME, gateway.lastAppliedVolume)

    // External stream echo within 350ms window is ignored.
    nowMs = 1_200L
    bridge.emitExternalVolumeChange(90)
    assertEquals(140, controller.playbackState.value.volume)

    // External hardware key change after echo window updates deck slider without mutating PCM DSP.
    nowMs = 1_500L
    bridge.emitExternalVolumeChange(210)
    assertEquals(210, controller.playbackState.value.volume)
    assertEquals(PlaybackState.MAX_VOLUME, gateway.lastAppliedVolume)

    controller.close()
  }

  @Test
  fun volumeKeyMode_independentDeck_appliesPcmDspWithoutWritingSystemStream() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "independent_deck.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val bridge = FakeSystemAudioBridge(supportsSystemVolumeSync = true, initialStreamVolume = 180)
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = store,
        scope = backgroundScope,
        systemAudioBridge = bridge,
      )
    advanceUntilIdle()

    controller.setVolumeKeyMode(VolumeKeyMode.INDEPENDENT_DECK)
    controller.setVolume(77)

    assertEquals(77, controller.playbackState.value.volume)
    assertEquals(77, gateway.lastAppliedVolume)
    assertTrue(bridge.setStreamCalls.isEmpty())

    // External system volume changes must not override INDEPENDENT_DECK slider.
    bridge.emitExternalVolumeChange(250)
    assertEquals(77, controller.playbackState.value.volume)

    controller.close()
  }

  @Test
  fun outputRouteDisconnectAndReconnect_respectsPauseAndAutoResumeToggles() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "route_recovery.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val bridge = FakeSystemAudioBridge()
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = store,
        scope = backgroundScope,
        systemAudioBridge = bridge,
      )
    advanceUntilIdle()

    controller.replaceQueue(listOf(track("t0"), track("t1")), startIndex = 0, autoPlay = true)
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)

    // Default pauseOnDisconnect=true pauses playback; autoResumeOnReconnect=false keeps it paused.
    bridge.routeListener?.onAudioBecomingNoisy()
    assertEquals(PlaybackStatus.PAUSED, controller.playbackState.value.status)
    bridge.routeListener?.onExternalOutputConnected()
    assertEquals(PlaybackStatus.PAUSED, controller.playbackState.value.status)

    // Enabling autoResumeOnReconnect resumes playback only if paused by disconnect.
    controller.setAutoResumeOnReconnect(true)
    controller.play()
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)
    bridge.routeListener?.onAudioBecomingNoisy()
    assertEquals(PlaybackStatus.PAUSED, controller.playbackState.value.status)
    bridge.routeListener?.onExternalOutputConnected()
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)

    // Disabling pauseOnDisconnect forwards flag to gateway and leaves playback playing.
    controller.setPauseOnDisconnect(false)
    assertFalse(gateway.handleAudioBecomingNoisyEnabled)
    bridge.routeListener?.onAudioBecomingNoisy()
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)

    controller.close()
  }

  @Test
  fun onTrackPlaybackError_autoSkipsEmitsNoticeAndStopsOnConsecutiveErrorLoopGuard() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "playback_error.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    val t0 = track("t0")
    val t1 = track("t1")
    controller.replaceQueue(listOf(t0, t1), startIndex = 0, autoPlay = true)
    assertNull(controller.playbackRecoveryNotice.value)

    // First broken track skips to next track and emits actionable notice.
    gateway.gatewayListener?.onTrackPlaybackError(0, t0, "FILE NOT FOUND")
    assertEquals(1, controller.playbackState.value.currentIndex)
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)
    assertEquals(1, gateway.selectTrackCount)
    assertEquals(
      PlaybackRecoveryNotice.MissingTrackSkipped(
        track = t0,
        reason = "FILE NOT FOUND",
        autoSkippedToNext = true,
      ),
      controller.playbackRecoveryNotice.value,
    )

    // Second consecutive broken track hits loop guard and stops cleanly instead of spinning forever.
    gateway.gatewayListener?.onTrackPlaybackError(1, t1, "PERMISSION REVOKED")
    assertEquals(PlaybackStatus.STOPPED, controller.playbackState.value.status)
    assertEquals(
      PlaybackRecoveryNotice.MissingTrackSkipped(
        track = t1,
        reason = "PERMISSION REVOKED",
        autoSkippedToNext = false,
      ),
      controller.playbackRecoveryNotice.value,
    )

    controller.dismissPlaybackRecoveryNotice()
    assertNull(controller.playbackRecoveryNotice.value)

    controller.close()
  }

  @Test
  fun removeTrackByUri_removesBrokenTrackFromQueue() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "remove_uri.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    val t0 = track("t0")
    val t1 = track("t1")
    controller.replaceQueue(listOf(t0, t1), startIndex = 0, autoPlay = false)

    controller.removeTrackByUri(t0.uriString)
    assertEquals(listOf(t1), controller.playbackState.value.queue)
    assertEquals(0, controller.playbackState.value.currentIndex)

    controller.close()
  }

  @Test
  fun outputRouteDisconnect_marksDisconnectPauseEvenWhenGatewayPausedSlightlyBeforeNoisyBroadcast() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "noisy_race.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val bridge = FakeSystemAudioBridge()
    var nowMs = 2_000L
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = store,
        scope = backgroundScope,
        systemAudioBridge = bridge,
        nowMsProvider = { nowMs },
      )
    advanceUntilIdle()

    controller.setAutoResumeOnReconnect(true)
    controller.replaceQueue(listOf(track("t0")), startIndex = 0, autoPlay = true)
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)

    // ExoPlayer's internal noisy handler paused slightly before AndroidSystemAudioBridge broadcast arrives.
    gateway.gatewayListener?.onPlaybackStatusChanged(isPlaying = false, isEnded = false)
    assertEquals(PlaybackStatus.PAUSED, controller.playbackState.value.status)

    nowMs = 2_400L
    bridge.routeListener?.onAudioBecomingNoisy()
    bridge.routeListener?.onExternalOutputConnected()
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)

    controller.close()
  }

  @Test
  fun deterministicShuffle_randomizesFirstTrackFromLibrary_stepsSequentially_andRestoresUnshuffledOrder() = runTest {
    val tracks = (0 until 8).map { idx -> track("t$idx") }

    // 1. Playing from library with shuffle ON randomizes track 0 across different RNG seeds
    val observedFirstIds = mutableSetOf<String>()
    for (seed in 1..4) {
      val sStore = createPreferencesStore(File(tempFolder.root, "shuf_first_$seed.preferences_pb"), backgroundScope)
      val sGateway = FakeAudioEngineGateway()
      val sController =
        Media3AudioEngineController(
          gateway = sGateway,
          preferencesStore = sStore,
          scope = backgroundScope,
          random = kotlin.random.Random(seed),
        )
      advanceUntilIdle()
      sController.toggleShuffle()
      sController.replaceQueue(tracks, startIndex = 0, autoPlay = true)
      observedFirstIds += sController.playbackState.value.currentTrack!!.id
      sController.close()
    }
    assertTrue("Expected randomized first song across seeds, got $observedFirstIds", observedFirstIds.size > 1)

    // 2. Next & Previous walk deterministically forward/backward through the permuted queue
    val store = createPreferencesStore(File(tempFolder.root, "shuf_det.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = store,
        scope = backgroundScope,
        random = kotlin.random.Random(42),
      )
    advanceUntilIdle()

    controller.toggleShuffle()
    controller.replaceQueue(tracks, startIndex = 0, autoPlay = true)

    val shuffledOrder = controller.playbackState.value.queue.map { it.id }
    assertEquals(tracks.map { it.id }.toSet(), shuffledOrder.toSet())
    assertEquals(0, controller.playbackState.value.currentIndex)

    for (expectedIdx in 1..shuffledOrder.lastIndex) {
      controller.next()
      assertEquals(expectedIdx, controller.playbackState.value.currentIndex)
      assertEquals(shuffledOrder[expectedIdx], controller.playbackState.value.currentTrack?.id)
    }

    gateway.positionMs = 500L
    for (expectedIdx in shuffledOrder.lastIndex - 1 downTo 2) {
      controller.previous()
      assertEquals(expectedIdx, controller.playbackState.value.currentIndex)
      assertEquals(shuffledOrder[expectedIdx], controller.playbackState.value.currentTrack?.id)
    }

    // 3. Enqueue while shuffled keeps played/active prefix intact & appends randomized additions
    val activeTrackId = controller.playbackState.value.currentTrack!!.id
    val expectedPrefix = controller.playbackState.value.queue.take(3).map { it.id }
    controller.enqueueTracks(listOf(track("t8"), track("t9")))
    val afterEnqueueIds = controller.playbackState.value.queue.map { it.id }
    assertEquals(expectedPrefix, afterEnqueueIds.take(3))
    assertEquals(10, afterEnqueueIds.size)
    assertEquals(activeTrackId, controller.playbackState.value.currentTrack?.id)

    // 4. Toggling shuffle OFF restores original unshuffled order around the playing track
    controller.toggleShuffle()
    assertFalse(controller.playbackState.value.shuffle)
    assertEquals(listOf("t0", "t1", "t2", "t3", "t4", "t5", "t6", "t7", "t8", "t9"), controller.playbackState.value.queue.map { it.id })
    assertEquals(activeTrackId, controller.playbackState.value.currentTrack?.id)

    // 5. Toggling shuffle ON while playing anchors currentTrack at index 0 and shuffles remaining tracks
    controller.toggleShuffle()
    assertTrue(controller.playbackState.value.shuffle)
    assertEquals(0, controller.playbackState.value.currentIndex)
    assertEquals(activeTrackId, controller.playbackState.value.currentTrack?.id)
    assertEquals(10, controller.playbackState.value.queue.size)
    assertEquals(activeTrackId, controller.playbackState.value.queue.first().id)

    // 6. Switching OFF, selecting a middle ordered track (index 5 = t5), and toggling shuffle ON
    //    pins t5 at index 0 (#1) while shuffling tracks 1..9 underneath
    controller.toggleShuffle()
    controller.playTrackAt(5)
    assertEquals("t5", controller.playbackState.value.currentTrack?.id)
    assertEquals(5, controller.playbackState.value.currentIndex)
    controller.toggleShuffle()
    assertTrue(controller.playbackState.value.shuffle)
    assertEquals(0, controller.playbackState.value.currentIndex)
    assertEquals("t5", controller.playbackState.value.currentTrack?.id)
    assertEquals("t5", controller.playbackState.value.queue.first().id)
    assertEquals(tracks.map { it.id }.toSet() + setOf("t8", "t9"), controller.playbackState.value.queue.map { it.id }.toSet())

    controller.close()
  }

  @Test
  fun lowLatencyAudioBuffer_propagatesToGateway() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "low_latency.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    controller.setLowLatencyAudioBuffer(true)
    assertEquals(true, gateway.lastLowLatencyAudioBuffer)

    controller.setLowLatencyAudioBuffer(false)
    assertEquals(false, gateway.lastLowLatencyAudioBuffer)

    controller.close()
  }

  @Test
  fun moveTracksBy_movesContiguousAndNonContiguousSelections_preservesCurrentIndexAndBounds() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "move_multi.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    advanceUntilIdle()

    val tracks = listOf(track("t0"), track("t1"), track("t2"), track("t3"))
    controller.replaceQueue(tracks, startIndex = 1, autoPlay = true) // playing t1

    // Move non-contiguous selection {0, 2} down by +1 -> [t1, t0, t3, t2], active t1 shifts 1 -> 0
    controller.moveTracksBy(setOf(0, 2), delta = 1)
    assertEquals(listOf("t1", "t0", "t3", "t2"), controller.playbackState.value.queue.map { it.id })
    assertEquals(0, controller.playbackState.value.currentIndex)
    assertEquals("t1", controller.playbackState.value.currentTrack?.id)
    assertEquals(listOf("t1", "t0", "t3", "t2"), gateway.queue.map { it.id })

    // Bottom boundary clamp: {1, 3} cannot move further down -> no-op
    val syncBeforeNoOp = gateway.syncQueueCount
    controller.moveTracksBy(setOf(1, 3), delta = 1)
    assertEquals(listOf("t1", "t0", "t3", "t2"), controller.playbackState.value.queue.map { it.id })
    assertEquals(syncBeforeNoOp, gateway.syncQueueCount)

    // Move {1, 3} back up by -1 -> restores [t0, t1, t2, t3] and active index 1
    controller.moveTracksBy(setOf(1, 3), delta = -1)
    assertEquals(listOf("t0", "t1", "t2", "t3"), controller.playbackState.value.queue.map { it.id })
    assertEquals(1, controller.playbackState.value.currentIndex)

    // Top boundary clamp: {0, 2} cannot move further up -> no-op
    val syncBeforeTopNoOp = gateway.syncQueueCount
    controller.moveTracksBy(setOf(0, 2), delta = -1)
    assertEquals(listOf("t0", "t1", "t2", "t3"), controller.playbackState.value.queue.map { it.id })
    assertEquals(syncBeforeTopNoOp, gateway.syncQueueCount)

    // Multi-step contiguous block move {0, 1} +2 -> [t2, t3, t0, t1], t1 at index 3
    controller.moveTracksBy(setOf(0, 1), delta = 2)
    assertEquals(listOf("t2", "t3", "t0", "t1"), controller.playbackState.value.queue.map { it.id })
    assertEquals(3, controller.playbackState.value.currentIndex)

    controller.close()
  }

  @Test
  fun duplicateTrackIds_preserveExactInstanceIndexAcrossSortReverseRemoveShuffleAndCrossfade() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "dup_ids.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, this, random = kotlin.random.Random(7))
    advanceUntilIdle()

    val a0 = track("dupA", title = "Alpha", fileName = "01_a.mp3")
    val b1 = track("uniqueB", title = "Bravo", fileName = "02_b.mp3")
    val a2 = track("dupA", title = "Alpha", fileName = "01_a.mp3")
    val c3 = track("uniqueC", title = "Charlie", fileName = "03_c.mp3")
    controller.replaceQueue(listOf(c3, a0, b1, a2), startIndex = 3, autoPlay = true) // playing second dupA at index 3
    assertEquals(3, controller.playbackState.value.currentIndex)

    // Reverse: [a2(0), b1(1), a0(2), c3(3)] -> playing instance must now be at index 0, NOT index 2!
    controller.reverseQueue()
    assertEquals(0, controller.playbackState.value.currentIndex)

    // Sort by TITLE: [a2(0), a0(1), b1(2), c3(3)] -> playing instance remains at index 0
    controller.sortQueue(PlaylistSortOrder.TITLE)
    assertEquals(0, controller.playbackState.value.currentIndex)

    // Remove the OTHER duplicate at index 1 -> playing instance at index 0 remains playing
    controller.removeIndices(setOf(1))
    assertEquals(listOf("dupA", "uniqueB", "uniqueC"), controller.playbackState.value.queue.map { it.id })
    assertEquals(0, controller.playbackState.value.currentIndex)

    // Now test removing the playing duplicate itself when a second copy remains in the queue
    val dupQueue = listOf(a0, b1, a2)
    controller.replaceQueue(dupQueue, startIndex = 0, autoPlay = true) // playing index 0
    controller.removeIndices(setOf(0)) // removes playing instance 0 -> must advance to index 0 (b1), NOT jump to dup at index 1
    assertEquals("uniqueB", controller.playbackState.value.currentTrack?.id)
    assertEquals(0, controller.playbackState.value.currentIndex)

    // Test shuffle ON/OFF preserving exact second occurrence of duplicate ID
    controller.replaceQueue(listOf(a0, b1, a2, c3), startIndex = 2, autoPlay = true) // playing second dupA (index 2)
    controller.toggleShuffle()
    assertEquals(0, controller.playbackState.value.currentIndex)
    controller.toggleShuffle()
    assertEquals(2, controller.playbackState.value.currentIndex)

    // Crossfade transition restart keeps polling alive
    controller.setDspSettings(DspSettings(crossfadeSeconds = 4))
    gateway.gatewayListener?.onCrossfadeTrackAdvanced(3, c3)
    assertEquals(3, controller.playbackState.value.currentIndex)
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)

    controller.close()
    advanceUntilIdle()
  }

  @Test
  fun setUiVisibility_backgroundedOrDeckHidden_parksPollingJobsAndPushesCaptureConfig() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "vis_gate.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, this)
    controller.awaitInitialHydration()

    val tracks = listOf(track("v1", durationMs = 180_000L))
    controller.replaceQueue(tracks, startIndex = 0, autoPlay = true)
    advanceTimeBy(40L)
    runCurrent()
    assertEquals(VisualizerMode.SPECTRUM to true, gateway.lastVisualizerConfig)
    val pollsBeforeHide = gateway.readVisualizerFrameCount
    assertTrue(pollsBeforeHide > 0)

    // Expanding queue sheet hides deck while keeping app foregrounded -> parks visualizer polling
    controller.setUiVisibility(isAppForeground = true, isDeckVisible = false)
    assertEquals(VisualizerMode.SPECTRUM to false, gateway.lastVisualizerConfig)
    assertEquals(VisualizerFrame.SILENT, controller.visualizerFrame.value)
    val pollsAfterDeckHide = gateway.readVisualizerFrameCount
    advanceTimeBy(200L)
    runCurrent()
    assertEquals(pollsAfterDeckHide, gateway.readVisualizerFrameCount)

    // App backgrounded with crossfade disabled -> parks positionJob too (advanceUntilIdle terminates!)
    gateway.positionMs = 45_000L
    controller.setUiVisibility(isAppForeground = false, isDeckVisible = false)
    advanceUntilIdle()
    // positionMs was NOT polled while backgrounded without crossfade
    assertTrue(controller.playbackState.value.positionMs < 45_000L)

    // Returning to foreground immediately refreshes positionMs from gateway and resumes polling
    controller.setUiVisibility(isAppForeground = true, isDeckVisible = true)
    assertEquals(45_000L, controller.playbackState.value.positionMs)
    assertEquals(VisualizerMode.SPECTRUM to true, gateway.lastVisualizerConfig)
    advanceTimeBy(32L)
    runCurrent()
    assertTrue(gateway.readVisualizerFrameCount > pollsAfterDeckHide)

    controller.close()
    advanceUntilIdle()
  }

  @Test
  fun setUiVisibility_backgroundedWithCrossfade_throttlesFarFromWindowAndWakesInWindow() = runTest {
    val store = createPreferencesStore(File(tempFolder.root, "vis_xfade.preferences_pb"), backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, this)
    controller.awaitInitialHydration()

    controller.setDspSettings(DspSettings(crossfadeSeconds = 4))
    val tracks = listOf(track("x1", durationMs = 120_000L), track("x2", durationMs = 120_000L))
    controller.replaceQueue(tracks, startIndex = 0, autoPlay = true)
    gateway.positionMs = 10_000L

    // Background far from crossfade trigger window (110s remaining vs 5.5s trigger window):
    // ticks at 0ms then sleeps up to 1,500ms instead of waking at 100ms (<= 2 ticks in 1,000ms).
    controller.setUiVisibility(isAppForeground = false, isDeckVisible = false)
    gateway.crossfadeTickCount = 0
    advanceTimeBy(1_000L)
    runCurrent()
    assertTrue("Expected throttled background ticks <= 2, got ${gateway.crossfadeTickCount}", gateway.crossfadeTickCount <= 2)
    // Background polling does not churn foreground UI positionMs flow
    assertNotEquals(10_000L, controller.playbackState.value.positionMs)

    // Returning to foreground snaps position and resumes 100ms cadence immediately
    gateway.positionMs = 117_000L
    controller.setUiVisibility(isAppForeground = true, isDeckVisible = true)
    assertEquals(117_000L, controller.playbackState.value.positionMs)
    val ticksBeforeResume = gateway.crossfadeTickCount
    advanceTimeBy(350L)
    runCurrent()
    assertTrue(gateway.crossfadeTickCount >= ticksBeforeResume + 3)

    controller.close()
    advanceUntilIdle()
  }

  @Test
  fun serviceSnapshotRecovery_hydratesVisualizerAndTimeDisplayModeAndPushesConfig() = runTest {
    val storeFile = File(tempFolder.root, "vis_recover.preferences_pb")
    val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val seedStore = createPreferencesStore(storeFile, seedScope)
    seedStore.saveVisualizerMode(VisualizerMode.VU_TRUE_PEAK)
    seedStore.saveTimeDisplayMode(TimeDisplayMode.REMAINING)
    seedScope.coroutineContext.job.cancelAndJoin()

    val store = createPreferencesStore(storeFile, backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val controller = Media3AudioEngineController(gateway, store, backgroundScope)
    val tracks = listOf(track("rec-1", durationMs = 180_000L))

    // Simulate service snapshot arriving before DataStore finishes initial hydration
    gateway.gatewayListener?.onServiceSnapshotRecovered(
      ServiceRuntimeSnapshot(
        status = PlaybackStatus.PLAYING,
        queue = tracks,
        currentIndex = 0,
        positionMs = 12_000L,
        volume = 180,
        balance = 0,
        shuffle = false,
        repeatMode = RepeatMode.ALL,
        equalizer = EqualizerState(),
        dspSettings = DspSettings(),
      ),
    )
    controller.awaitInitialHydration()
    runCurrent()

    assertEquals(VisualizerMode.VU_TRUE_PEAK, controller.playbackState.value.visualizerMode)
    assertEquals(TimeDisplayMode.REMAINING, controller.playbackState.value.timeDisplayMode)
    assertEquals(VisualizerMode.VU_TRUE_PEAK to true, gateway.lastVisualizerConfig)

    controller.close()
    runCurrent()
  }

  private class InMemorySessionBytes : com.droidamp.player.interop.ByteStoreGateway {
    val map = LinkedHashMap<String, ByteArray>()
    override fun readBytes(fileName: String): ByteArray? = map[fileName]
    override fun writeBytes(fileName: String, bytes: ByteArray) { map[fileName] = bytes.copyOf() }
    override fun delete(fileName: String) { map.remove(fileName) }
  }

  @Test
  fun coldLaunchHydratesSavedSessionAtSavedPositionWithoutAutoPlaying() = runTest {
    val storeFile = File(tempFolder.root, "session_hydrate.preferences_pb")
    val prefsStore = createPreferencesStore(storeFile, backgroundScope)
    val bytes = InMemorySessionBytes()
    val sessionStore = PlaybackSessionStore(bytes, kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler))
    val t1 = track("t1", durationMs = 180_000L)
    val t2 = track("t2", durationMs = 200_000L)
    sessionStore.save(
      PlaybackSessionSnapshot(
        queue = listOf(t2, t1),
        unshuffledQueue = listOf(t1, t2),
        currentIndex = 1,
        positionMs = 47_500L,
        savedAtEpochMs = 1000L,
      ),
    )

    val gateway = FakeAudioEngineGateway()
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = prefsStore,
        scope = this,
        sessionStore = sessionStore,
      )
    controller.awaitInitialHydration()
    runCurrent()

    val state = controller.playbackState.value
    assertEquals(PlaybackStatus.PAUSED, state.status)
    assertEquals(listOf(t2, t1), state.queue)
    assertEquals(1, state.currentIndex)
    assertEquals(47_500L, state.positionMs)
    assertFalse(gateway.isPlaying)
    assertEquals(47_500L, gateway.positionMs)

    controller.play()
    assertEquals(PlaybackStatus.PLAYING, controller.playbackState.value.status)
    assertTrue(gateway.isPlaying)

    controller.close()
    advanceUntilIdle()
  }

  @Test
  fun userQueueMutationBeforeHydrationPreventsStaleSessionOverwrite() = runTest {
    val storeFile = File(tempFolder.root, "session_race.preferences_pb")
    val prefsStore = createPreferencesStore(storeFile, backgroundScope)
    val bytes = InMemorySessionBytes()
    val sessionStore = PlaybackSessionStore(bytes, kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler))
    val staleTrack = track("stale", durationMs = 180_000L)
    val newTrack = track("fresh", durationMs = 200_000L)
    sessionStore.save(
      PlaybackSessionSnapshot(
        queue = listOf(staleTrack),
        unshuffledQueue = listOf(staleTrack),
        currentIndex = 0,
        positionMs = 30_000L,
        savedAtEpochMs = 1000L,
      ),
    )

    val gateway = FakeAudioEngineGateway()
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = prefsStore,
        scope = this,
        sessionStore = sessionStore,
      )
    // User starts new track (e.g. Open With) BEFORE initial hydration executes
    controller.replaceQueue(listOf(newTrack), startIndex = 0, autoPlay = true)
    controller.awaitInitialHydration()
    runCurrent()

    assertEquals(listOf(newTrack), controller.playbackState.value.queue)
    assertEquals(listOf(newTrack), sessionStore.load()?.queue)

    controller.close()
    advanceUntilIdle()
  }

  @Test
  fun restoreQueueSnapshotRestoresQueueIndexPositionAndStatus() = runTest {
    val storeFile = File(tempFolder.root, "session_undo.preferences_pb")
    val prefsStore = createPreferencesStore(storeFile, backgroundScope)
    val bytes = InMemorySessionBytes()
    val sessionStore = PlaybackSessionStore(bytes, kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler))
    val gateway = FakeAudioEngineGateway()
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = prefsStore,
        scope = this,
        sessionStore = sessionStore,
      )
    controller.awaitInitialHydration()

    val old1 = track("o1", durationMs = 200_000L)
    val old2 = track("o2", durationMs = 210_000L)
    val replacement = track("rep", durationMs = 150_000L)
    controller.replaceQueue(listOf(replacement), startIndex = 0, autoPlay = true)

    controller.restoreQueueSnapshot(
      tracks = listOf(old1, old2),
      unshuffledTracks = listOf(old1, old2),
      currentIndex = 1,
      positionMs = 63_000L,
      targetStatus = PlaybackStatus.PAUSED,
    )
    runCurrent()

    val restored = controller.playbackState.value
    assertEquals(PlaybackStatus.PAUSED, restored.status)
    assertEquals(listOf(old1, old2), restored.queue)
    assertEquals(1, restored.currentIndex)
    assertEquals(63_000L, restored.positionMs)
    assertFalse(gateway.isPlaying)
    assertEquals(1, gateway.currentIndex)

    controller.close()
    advanceUntilIdle()
  }

  @Test
  fun resolveColdPlaybackConfigurationHydratesDspEqPeqRepeatAndVolumeModes() {
    val eq =
      EqualizerState(
        enabled = true,
        preampDb = -3.0f,
        bandsDb = ClassicWinampPresets.ROCK.bandsDb,
        activePresetName = ClassicWinampPresets.ROCK.name,
      )
    val peq = ParametricEqState(enabled = true, activeProfileId = "hd650", preampDb = -2.5f)
    val dsp = DspSettings(gaplessEnabled = false, crossfadeSeconds = 6, limiterEnabled = true)
    val snapshot =
      DspPreferencesSnapshot(
        dspSettings = dsp,
        equalizer = eq,
        volume = 142,
        balance = -18,
        shuffle = true,
        repeatMode = RepeatMode.ALL,
      )

    val syncSystem =
      resolveColdPlaybackConfiguration(
        dspSnapshot = snapshot,
        appPrefs =
          AppPreferences(
            volumeKeyMode = VolumeKeyMode.SYNC_SYSTEM,
            pauseOnDisconnect = false,
            audioBufferMode = AudioBufferMode.STANDARD,
          ),
        parametricEq = peq,
      )
    assertEquals(PlaybackState.MAX_VOLUME, syncSystem.volume)
    assertEquals(eq, syncSystem.equalizer)
    assertEquals(peq, syncSystem.parametricEq)
    assertEquals(dsp.sanitized(), syncSystem.dspSettings)
    assertEquals(-18, syncSystem.balance)
    assertEquals(RepeatMode.ALL, syncSystem.repeatMode)
    assertTrue(syncSystem.shuffle)
    assertFalse(syncSystem.handleAudioBecomingNoisy)
    assertFalse(syncSystem.lowLatencyAudioBuffer)

    val independentRemember =
      resolveColdPlaybackConfiguration(
        dspSnapshot = snapshot,
        appPrefs =
          AppPreferences(
            volumeKeyMode = VolumeKeyMode.INDEPENDENT_DECK,
            startupVolumeMode = StartupVolumeMode.REMEMBER_LAST,
          ),
        parametricEq = peq,
      )
    assertEquals(142, independentRemember.volume)

    val independentReset =
      resolveColdPlaybackConfiguration(
        dspSnapshot = snapshot,
        appPrefs =
          AppPreferences(
            volumeKeyMode = VolumeKeyMode.INDEPENDENT_DECK,
            startupVolumeMode = StartupVolumeMode.CLASSIC_80_PERCENT,
          ),
        parametricEq = peq,
      )
    assertEquals(PlaybackState.DEFAULT_COLD_LAUNCH_VOLUME, independentReset.volume)
  }

  @Test
  fun serviceSnapshotRecoveryPreservesUnshuffledOrderAndSystemVolumeSync() = runTest {
    val storeFile = File(tempFolder.root, "snapshot_recovery.preferences_pb")
    val prefsStore = createPreferencesStore(storeFile, backgroundScope)
    val gateway = FakeAudioEngineGateway()
    val bridge = FakeSystemAudioBridge(supportsSystemVolumeSync = true, initialStreamVolume = 175)
    val controller =
      Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = prefsStore,
        scope = backgroundScope,
        systemAudioBridge = bridge,
      )
    runCurrent()
    controller.awaitInitialHydration()

    val t1 = track("t1", durationMs = 120_000L)
    val t2 = track("t2", durationMs = 150_000L)
    gateway.gatewayListener?.onServiceSnapshotRecovered(
      ServiceRuntimeSnapshot(
        status = PlaybackStatus.PLAYING,
        queue = listOf(t2, t1),
        currentIndex = 0,
        positionMs = 34_000L,
        volume = PlaybackState.MAX_VOLUME,
        balance = 12,
        shuffle = true,
        repeatMode = RepeatMode.ALL,
        equalizer = EqualizerState(enabled = true),
        dspSettings = DspSettings(crossfadeSeconds = 4),
        unshuffledQueue = listOf(t1, t2),
      ),
    )

    val recovered = controller.playbackState.value
    assertEquals(PlaybackStatus.PLAYING, recovered.status)
    assertEquals(175, recovered.volume)
    assertEquals(listOf(t1, t2), controller.currentUnshuffledQueue())

    // Toggling shuffle OFF should restore unshuffledQueue order rather than staying shuffled
    controller.toggleShuffle()
    assertEquals(listOf(t1, t2), controller.playbackState.value.queue)
    assertEquals(1, controller.playbackState.value.currentIndex)

    controller.close()
    advanceUntilIdle()
  }
}
