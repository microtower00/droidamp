package com.droidamp.player.audio.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.UsbDacRouteStatus
import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.domain.contract.AudioEngineController
import com.droidamp.player.domain.contract.PlaybackRecoveryNotice
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ChannelMode
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqPreset
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.domain.model.PlaylistSortOrder
import com.droidamp.player.domain.model.RepeatMode
import com.droidamp.player.domain.model.TimeDisplayMode
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.domain.model.VisualizerMode
import com.droidamp.player.domain.model.WinampEqSpec
import com.droidamp.player.storage.StartupVolumeMode
import com.droidamp.player.storage.VolumeKeyMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.Arrays
import java.util.Locale

enum class RemoteTransportAction {
  PLAY,
  PAUSE,
  STOP,
  NEXT,
  PREVIOUS,
}

data class ServiceRuntimeSnapshot(
  val status: PlaybackStatus,
  val queue: List<AudioTrack>,
  val currentIndex: Int,
  val positionMs: Long,
  val volume: Int,
  val balance: Int,
  val shuffle: Boolean,
  val repeatMode: RepeatMode,
  val equalizer: EqualizerState,
  val dspSettings: DspSettings,
  val unshuffledQueue: List<AudioTrack> = queue,
)

/**
 * Pure-Kotlin gateway decoupling [Media3AudioEngineController] from Android's
 * Media3 ExoPlayer/MediaSessionService so 100% of controller logic runs in pure JVM tests.
 */
interface AudioEngineGateway {
  interface Listener {
    fun onPlaybackStatusChanged(isPlaying: Boolean, isEnded: Boolean)
    fun onGaplessTrackChanged(newIndex: Int, trackId: String?)
    fun onAudioFormatUpdated(
      bitrateKbps: Int?,
      sampleRateHz: Int?,
      channelMode: ChannelMode?,
      durationMs: Long?,
    )
    fun onExtendedFormatUpdated(bitDepth: Int?, codecLabel: String?) {}
    fun onUsbDacRouteStatusChanged(status: UsbDacRouteStatus) {}
    fun onReplayGainMetadataParsed(trackId: String?, metadata: ReplayGainMetadata)
    fun onCrossfadeTrackAdvanced(newIndex: Int, newTrack: AudioTrack)
    fun onRemoteTransportAction(action: RemoteTransportAction)
    fun onRemoteSeekTo(positionMs: Long)
    fun onServiceSnapshotRecovered(snapshot: ServiceRuntimeSnapshot) {}
    fun onTrackPlaybackError(trackIndex: Int, track: AudioTrack?, reason: String) {}
  }

  /**
   * True when the underlying player manages queue transitions (including shuffled/repeat
   * exhaustion) internally and only emits `isEnded = true` after the full playlist finishes.
   */
  val managesPlaylistTransitions: Boolean
    get() = false

  fun setListener(listener: Listener?)
  fun setQueue(tracks: List<AudioTrack>, startIndex: Int, playWhenReady: Boolean)
  fun restoreQueueAtPosition(
    tracks: List<AudioTrack>,
    startIndex: Int,
    positionMs: Long,
  ) {
    setQueue(tracks, startIndex, playWhenReady = false)
    if (positionMs > 0L) seekTo(positionMs)
  }
  fun syncQueueWithoutInterrupting(tracks: List<AudioTrack>, currentIndex: Int)
  fun selectTrackAt(index: Int, playWhenReady: Boolean)
  fun play()
  fun pause()
  fun stop()
  fun seekTo(positionMs: Long)
  fun setRepeatMode(mode: RepeatMode)
  fun setShuffleEnabled(enabled: Boolean)
  fun applyDspSettings(settings: DspSettings)
  fun applyEqualizerState(state: EqualizerState)
  fun applyParametricEqState(state: ParametricEqState) {}
  fun applyOutputDeviceIsHeadphoneOrUsbDac(isHeadphoneOrUsbDac: Boolean) {}
  fun applyVolume(volume0To255: Int)
  fun applyBalance(balanceMinus127To127: Int)
  fun applyReplayGainMetadata(metadata: ReplayGainMetadata)
  fun readVisualizerFrame(isPlaying: Boolean): VisualizerFrame
  fun applyVisualizerConfig(
    mode: VisualizerMode,
    capturePcm: Boolean,
  ) {}
  fun resetVisualizer()
  fun clearClipIndicator() {}
  fun currentPositionMs(): Long
  fun currentDurationMs(): Long
  fun onCrossfadeProgressTick(
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    currentTrack: AudioTrack?,
    nextCandidate: CrossfadeController.NextTrackCandidate?,
  )
  fun cancelCrossfade()
  fun setHandleAudioBecomingNoisy(enabled: Boolean) {}
  fun setLowLatencyAudioBuffer(enabled: Boolean) {}
  fun refreshMediaNotification() {}
  fun release() {}
}

/**
 * Production [AudioEngineController] backed by [AudioEngineGateway] (connected to
 * [DroidAmpPlaybackService] on Android) and [DspPreferencesStore] for DataStore persistence.
 */
class Media3AudioEngineController @JvmOverloads constructor(
  private val gateway: AudioEngineGateway,
  private val preferencesStore: DspPreferencesStore,
  private val scope: CoroutineScope,
  private val visualizerPollIntervalMs: Long = VISUALIZER_POLL_INTERVAL_MS,
  private val positionPollIntervalMs: Long = POSITION_POLL_INTERVAL_MS,
  private val systemAudioBridge: SystemAudioBridge = NoOpSystemAudioBridge,
  private val nowMsProvider: () -> Long = System::currentTimeMillis,
  private val random: kotlin.random.Random = kotlin.random.Random.Default,
  private val sessionStore: PlaybackSessionStore? = null,
) : AudioEngineController, AudioEngineGateway.Listener, Closeable {

  private val _playbackState = MutableStateFlow(PlaybackState())
  override val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

  private val _visualizerFrame = MutableStateFlow(VisualizerFrame.SILENT)
  override val visualizerFrame: StateFlow<VisualizerFrame> = _visualizerFrame.asStateFlow()

  private val _dspSettings = MutableStateFlow(DspSettings())
  override val dspSettings: StateFlow<DspSettings> = _dspSettings.asStateFlow()

  private val _playbackRecoveryNotice = MutableStateFlow<PlaybackRecoveryNotice?>(null)
  override val playbackRecoveryNotice: StateFlow<PlaybackRecoveryNotice?> =
    _playbackRecoveryNotice.asStateFlow()

  override val activeOutputDevice: StateFlow<AudioOutputDeviceInfo> =
    systemAudioBridge.activeOutputDevice

  private val _usbDacRouteStatus = MutableStateFlow(UsbDacRouteStatus())
  override val usbDacRouteStatus: StateFlow<UsbDacRouteStatus> = _usbDacRouteStatus.asStateFlow()

  private val explicitReplayGainByTrackId = LinkedHashMap<String, ReplayGainMetadata>()
  private val fallbackReplayGainByUri = LinkedHashMap<String, ReplayGainMetadata>()
  private var parsedReplayGainForCurrentTrack: ReplayGainMetadata = ReplayGainMetadata.EMPTY

  private var volumeKeyMode: VolumeKeyMode = VolumeKeyMode.SYNC_SYSTEM
  private var pauseOnDisconnect: Boolean = true
  private var autoResumeOnReconnect: Boolean = false
  private var startupVolumeMode: StartupVolumeMode = StartupVolumeMode.REMEMBER_LAST
  private var deckInternalVolume: Int = PlaybackState.DEFAULT_COLD_LAUNCH_VOLUME
  private var pausedByOutputDisconnect: Boolean = false
  private var lastStatusBecamePausedByGatewayAtMs: Long = 0L
  private var consecutiveTrackErrorCount: Int = 0
  private var lastSentSystemVolumeAtMs: Long = 0L

  private var coldLaunchResetApplied = false
  private var volumeModifiedInSession = false
  private var balanceModifiedInSession = false
  private var equalizerModifiedInSession = false
  private var dspSettingsModifiedInSession = false
  private var shuffleModifiedInSession = false
  private var repeatModeModifiedInSession = false
  private var visualizerModeModifiedInSession = false
  private var timeDisplayModeModifiedInSession = false
  private var sessionRecoveredFromRunningService = false
  private var queueModifiedInSession = false

  private var nextQueueToken: Long = 1L
  private var queueTokens: List<Long> = emptyList()
  private var unshuffledQueue: List<AudioTrack> = emptyList()
  private var unshuffledTokens: List<Long> = emptyList()
  private var pendingShuffledNextIndex: Int? = null
  private var visualizerJob: Job? = null
  private var positionJob: Job? = null
  private var hydrationJob: Job? = null
  private var debounceSessionJob: Job? = null
  private var sessionWriterJob: Job? = null
  private var pendingSessionSnapshot: PlaybackSessionSnapshot? = null
  private var lastSessionSavedAtMs: Long = 0L
  private var isAppForeground = true
  private var isDeckVisible = true
  private var closed = false

  init {
    gateway.setListener(this)
    pushVisualizerConfig()
    gateway.applyOutputDeviceIsHeadphoneOrUsbDac(systemAudioBridge.activeOutputDevice.value.isHeadphoneOrUsbDac)
    if (isSystemSyncActive()) {
      val sysVol = systemAudioBridge.getStreamVolume0To255()
      _playbackState.update { it.copy(volume = sysVol) }
      gateway.applyVolume(PlaybackState.MAX_VOLUME)
    }
    systemAudioBridge.setVolumeChangeListener { streamVol ->
      if (!isSystemSyncActive()) return@setVolumeChangeListener
      if (nowMsProvider() - lastSentSystemVolumeAtMs < SYSTEM_VOLUME_ECHO_WINDOW_MS) {
        return@setVolumeChangeListener
      }
      _playbackState.update { it.copy(volume = streamVol.coerceIn(PlaybackState.MIN_VOLUME, PlaybackState.MAX_VOLUME)) }
    }
    systemAudioBridge.setOutputRouteListener(
      object : SystemAudioBridge.OutputRouteListener {
        override fun onAudioBecomingNoisy() {
          if (!pauseOnDisconnect) return
          val currentStatus = _playbackState.value.status
          when {
            currentStatus == PlaybackStatus.PLAYING -> {
              pause()
              pausedByOutputDisconnect = true
            }
            currentStatus == PlaybackStatus.PAUSED &&
              nowMsProvider() - lastStatusBecamePausedByGatewayAtMs <= GATEWAY_NOISY_PAUSE_WINDOW_MS -> {
              pausedByOutputDisconnect = true
            }
          }
        }

        override fun onExternalOutputConnected() {
          if (autoResumeOnReconnect &&
            pausedByOutputDisconnect &&
            _playbackState.value.status == PlaybackStatus.PAUSED &&
            _playbackState.value.queue.isNotEmpty()
          ) {
            pausedByOutputDisconnect = false
            play()
          }
        }

        override fun onActiveOutputDeviceChanged(device: AudioOutputDeviceInfo) {
          gateway.applyOutputDeviceIsHeadphoneOrUsbDac(device.isHeadphoneOrUsbDac)
        }
      },
    )
    hydrationJob =
      scope.launch {
        val snapshot = preferencesStore.loadSnapshot()
        if (closed) return@launch
        applyHydratedPreferences(snapshot)
        val savedSession = sessionStore?.load()
        if (closed) return@launch
        if (savedSession != null) {
          applyHydratedSession(savedSession)
        }
      }
  }

  private fun applyHydratedSession(saved: PlaybackSessionSnapshot) {
    if (sessionRecoveredFromRunningService || queueModifiedInSession) return
    val current = _playbackState.value
    if (current.queue.isNotEmpty() || saved.queue.isEmpty()) return

    val clean = saved.sanitized()
    if (clean.queue.isEmpty()) return
    val resolvedTokens = allocateQueueTokens(clean.queue.size)
    val resolvedUnshuffled =
      if (clean.unshuffledQueue.isNotEmpty()) clean.unshuffledQueue else clean.queue
    val resolvedUnshuffledTokens =
      matchUnshuffledTokens(
        unshuffled = resolvedUnshuffled,
        shuffledQueue = clean.queue,
        shuffledTokens = resolvedTokens,
      )
    val safeIdx = clean.currentIndex.coerceIn(0, clean.queue.lastIndex)
    val safePos = clean.positionMs.coerceAtLeast(0L)
    val restoredStatus = if (safePos > 0L) PlaybackStatus.PAUSED else PlaybackStatus.STOPPED

    queueTokens = resolvedTokens
    unshuffledQueue = resolvedUnshuffled
    unshuffledTokens = resolvedUnshuffledTokens
    pendingShuffledNextIndex = null

    _playbackState.update { state ->
      state.copy(
        status = restoredStatus,
        queue = clean.queue,
        currentIndex = safeIdx,
        positionMs = safePos,
      )
    }
    resetReplayGainForTrack(clean.queue[safeIdx])
    gateway.restoreQueueAtPosition(clean.queue, safeIdx, safePos)
  }

  private fun matchUnshuffledTokens(
    unshuffled: List<AudioTrack>,
    shuffledQueue: List<AudioTrack>,
    shuffledTokens: List<Long>,
  ): List<Long> {
    if (unshuffled.size == shuffledQueue.size && unshuffled == shuffledQueue) {
      return shuffledTokens
    }
    val tokensByKey = HashMap<Pair<String, String>, ArrayDeque<Long>>(shuffledQueue.size * 2)
    for (i in shuffledQueue.indices) {
      val track = shuffledQueue[i]
      val key = track.id to track.uriString
      tokensByKey.getOrPut(key) { ArrayDeque() }.addLast(shuffledTokens[i])
    }
    return List(unshuffled.size) { i ->
      val track = unshuffled[i]
      val deque = tokensByKey[track.id to track.uriString]
      if (deque != null && deque.isNotEmpty()) deque.removeFirst() else nextQueueToken++
    }
  }

  private fun isSystemSyncActive(): Boolean =
    volumeKeyMode == VolumeKeyMode.SYNC_SYSTEM && systemAudioBridge.supportsSystemVolumeSync

  private suspend fun applyHydratedPreferences(snapshot: DspPreferencesSnapshot) {
    if (sessionRecoveredFromRunningService) {
      _playbackState.update { state ->
        state.copy(
          visualizerMode =
            if (visualizerModeModifiedInSession) state.visualizerMode else snapshot.visualizerMode,
          timeDisplayMode =
            if (timeDisplayModeModifiedInSession) state.timeDisplayMode else snapshot.timeDisplayMode,
        )
      }
      pushVisualizerConfig()
      syncPollingForVisibility()
      return
    }

    val current = _playbackState.value
    val isStopped = current.status == PlaybackStatus.STOPPED
    val shouldPreserveRuntimeVolume =
      coldLaunchResetApplied || volumeModifiedInSession || !isStopped

    if (!volumeModifiedInSession && !coldLaunchResetApplied) {
      deckInternalVolume = snapshot.volume
    }

    val resolvedVolume =
      when {
        isSystemSyncActive() -> systemAudioBridge.getStreamVolume0To255()
        shouldPreserveRuntimeVolume -> current.volume
        else -> snapshot.volume
      }
    val resolvedBalance =
      if (balanceModifiedInSession) current.balance else snapshot.balance
    val resolvedShuffle =
      if (shuffleModifiedInSession) current.shuffle else snapshot.shuffle
    val resolvedRepeat =
      if (repeatModeModifiedInSession) current.repeatMode else snapshot.repeatMode
    val resolvedVisualizer =
      if (visualizerModeModifiedInSession) current.visualizerMode else snapshot.visualizerMode
    val resolvedTimeMode =
      if (timeDisplayModeModifiedInSession) current.timeDisplayMode else snapshot.timeDisplayMode
    val resolvedEq =
      if (equalizerModifiedInSession) current.equalizer else snapshot.equalizer
    val resolvedDsp =
      if (dspSettingsModifiedInSession) _dspSettings.value else snapshot.dspSettings

    _dspSettings.value = resolvedDsp.sanitized()
    _playbackState.update { state ->
      state.copy(
        volume = resolvedVolume,
        balance = resolvedBalance,
        shuffle = resolvedShuffle,
        repeatMode = resolvedRepeat,
        visualizerMode = resolvedVisualizer,
        timeDisplayMode = resolvedTimeMode,
        equalizer = resolvedEq,
      )
    }

    gateway.applyDspSettings(_dspSettings.value)
    gateway.applyEqualizerState(resolvedEq)
    gateway.applyVolume(
      if (isSystemSyncActive()) PlaybackState.MAX_VOLUME else resolvedVolume,
    )
    gateway.applyBalance(resolvedBalance)
    gateway.setShuffleEnabled(resolvedShuffle)
    gateway.setRepeatMode(resolvedRepeat)
    pushVisualizerConfig()
    syncPollingForVisibility()

    if (!isSystemSyncActive() && coldLaunchResetApplied && isStopped && snapshot.volume != resolvedVolume) {
      preferencesStore.saveVolume(resolvedVolume)
    }
  }

  override fun play() {
    queueModifiedInSession = true
    pausedByOutputDisconnect = false
    lastStatusBecamePausedByGatewayAtMs = 0L
    consecutiveTrackErrorCount = 0
    val state = _playbackState.value
    if (state.queue.isEmpty()) return
    val targetIndex = if (state.currentIndex in state.queue.indices) state.currentIndex else 0
    val indexChanged = targetIndex != state.currentIndex
    _playbackState.update {
      it.copy(status = PlaybackStatus.PLAYING, currentIndex = targetIndex)
    }
    if (indexChanged) {
      resetReplayGainForTrack(state.queue[targetIndex].id)
      gateway.selectTrackAt(targetIndex, playWhenReady = true)
    } else {
      gateway.play()
    }
    ensurePollingJobs()
    scheduleSessionSave(immediate = true)
  }

  override fun pause() {
    pausedByOutputDisconnect = false
    lastStatusBecamePausedByGatewayAtMs = 0L
    gateway.cancelCrossfade()
    val wasPlaying = _playbackState.value.status == PlaybackStatus.PLAYING
    if (!wasPlaying) return
    refreshPlaybackPositionNow()
    _playbackState.update { it.copy(status = PlaybackStatus.PAUSED) }
    gateway.pause()
    positionJob?.cancel()
    positionJob = null
    // Keep visualizerJob running until readVisualizerFrame(false) decays to SILENT.
    startVisualizerPollingIfNeeded()
    scheduleSessionSave(immediate = true)
  }

  override fun stop() {
    pausedByOutputDisconnect = false
    lastStatusBecamePausedByGatewayAtMs = 0L
    consecutiveTrackErrorCount = 0
    gateway.cancelCrossfade()
    _playbackState.update { it.copy(status = PlaybackStatus.STOPPED, positionMs = 0L) }
    positionJob?.cancel()
    positionJob = null
    visualizerJob?.cancel()
    visualizerJob = null
    gateway.resetVisualizer()
    _visualizerFrame.value = VisualizerFrame.SILENT
    gateway.stop()
    scheduleSessionSave(immediate = true)
  }

  override fun next() {
    queueModifiedInSession = true
    consecutiveTrackErrorCount = 0
    gateway.cancelCrossfade()
    val state = _playbackState.value
    if (state.queue.isEmpty()) return
    val nextIdx = computeManualNextIndex(state)
    pendingShuffledNextIndex = null
    val playWhenReady = state.status == PlaybackStatus.PLAYING
    _playbackState.update { it.copy(currentIndex = nextIdx, positionMs = 0L) }
    resetReplayGainForTrack(state.queue[nextIdx].id)
    gateway.selectTrackAt(nextIdx, playWhenReady = playWhenReady)
    scheduleSessionSave(immediate = true)
  }

  override fun previous() {
    queueModifiedInSession = true
    consecutiveTrackErrorCount = 0
    gateway.cancelCrossfade()
    val state = _playbackState.value
    if (state.queue.isEmpty()) return
    val livePos = maxOf(state.positionMs, gateway.currentPositionMs())
    if (livePos > PREVIOUS_RESTART_THRESHOLD_MS) {
      _playbackState.update { it.copy(positionMs = 0L) }
      gateway.seekTo(0L)
      scheduleSessionSave(immediate = true)
      return
    }
    val prevIdx = if (state.currentIndex <= 0) state.queue.lastIndex else state.currentIndex - 1
    pendingShuffledNextIndex = null
    val playWhenReady = state.status == PlaybackStatus.PLAYING
    _playbackState.update { it.copy(currentIndex = prevIdx, positionMs = 0L) }
    resetReplayGainForTrack(state.queue[prevIdx].id)
    gateway.selectTrackAt(prevIdx, playWhenReady = playWhenReady)
    scheduleSessionSave(immediate = true)
  }

  override fun seekTo(positionMs: Long) {
    queueModifiedInSession = true
    val state = _playbackState.value
    if (state.queue.isEmpty()) return
    gateway.cancelCrossfade()
    val duration = maxOf(state.durationMs, gateway.currentDurationMs()).coerceAtLeast(0L)
    val clamped =
      if (duration > 0L) {
        positionMs.coerceIn(0L, duration)
      } else {
        positionMs.coerceAtLeast(0L)
      }
    _playbackState.update { it.copy(positionMs = clamped) }
    gateway.seekTo(clamped)
    scheduleSessionSave(immediate = false)
  }

  override fun playTrackAt(index: Int) {
    queueModifiedInSession = true
    pausedByOutputDisconnect = false
    consecutiveTrackErrorCount = 0
    gateway.cancelCrossfade()
    val state = _playbackState.value
    if (index !in state.queue.indices) return
    pendingShuffledNextIndex = null
    _playbackState.update {
      it.copy(currentIndex = index, positionMs = 0L, status = PlaybackStatus.PLAYING)
    }
    resetReplayGainForTrack(state.queue[index].id)
    gateway.selectTrackAt(index, playWhenReady = true)
    ensurePollingJobs()
    scheduleSessionSave(immediate = true)
  }

  override fun replaceQueue(
    tracks: List<AudioTrack>,
    startIndex: Int,
    autoPlay: Boolean,
  ) {
    queueModifiedInSession = true
    pausedByOutputDisconnect = false
    consecutiveTrackErrorCount = 0
    gateway.cancelCrossfade()
    pendingShuffledNextIndex = null
    if (tracks.isEmpty()) {
      unshuffledQueue = emptyList()
      queueTokens = emptyList()
      unshuffledTokens = emptyList()
      _playbackState.update {
        it.copy(
          queue = emptyList(),
          currentIndex = -1,
          positionMs = 0L,
          status = PlaybackStatus.STOPPED,
        )
      }
      positionJob?.cancel()
      positionJob = null
      visualizerJob?.cancel()
      visualizerJob = null
      gateway.resetVisualizer()
      _visualizerFrame.value = VisualizerFrame.SILENT
      parsedReplayGainForCurrentTrack = ReplayGainMetadata.EMPTY
      gateway.clearReplayGainIfEmpty()
      gateway.setQueue(emptyList(), -1, false)
      scheduleSessionSave(immediate = true)
      return
    }

    val freshTokens = allocateQueueTokens(tracks.size)
    unshuffledQueue = tracks
    unshuffledTokens = freshTokens
    val safeRequested = startIndex.coerceIn(0, tracks.lastIndex)
    val (resolvedQueue, resolvedTokens, safeIndex) =
      if (_playbackState.value.shuffle && tracks.size > 1) {
        val paired = tracks.zip(freshTokens)
        if (startIndex <= 0) {
          val shuffledPairs = paired.shuffled(random)
          Triple(shuffledPairs.map { it.first }, shuffledPairs.map { it.second }, 0)
        } else {
          val picked = paired[safeRequested]
          val rest = paired.filterIndexed { i, _ -> i != safeRequested }.shuffled(random)
          val combined = listOf(picked) + rest
          Triple(combined.map { it.first }, combined.map { it.second }, 0)
        }
      } else {
        Triple(tracks, freshTokens, safeRequested)
      }
    queueTokens = resolvedTokens
    val nextStatus = if (autoPlay) PlaybackStatus.PLAYING else PlaybackStatus.STOPPED
    _playbackState.update {
      it.copy(
        queue = resolvedQueue,
        currentIndex = safeIndex,
        positionMs = 0L,
        status = nextStatus,
      )
    }
    resetReplayGainForTrack(resolvedQueue[safeIndex].id)
    gateway.setQueue(resolvedQueue, safeIndex, autoPlay)
    if (autoPlay) {
      ensurePollingJobs()
    } else {
      positionJob?.cancel()
      positionJob = null
    }
    scheduleSessionSave(immediate = true)
  }

  override fun currentUnshuffledQueue(): List<AudioTrack> =
    unshuffledQueue.ifEmpty { _playbackState.value.queue }

  override fun restoreQueueSnapshot(
    tracks: List<AudioTrack>,
    unshuffledTracks: List<AudioTrack>,
    currentIndex: Int,
    positionMs: Long,
    targetStatus: PlaybackStatus,
  ) {
    queueModifiedInSession = true
    pausedByOutputDisconnect = false
    consecutiveTrackErrorCount = 0
    gateway.cancelCrossfade()
    pendingShuffledNextIndex = null
    if (tracks.isEmpty()) {
      clearQueue()
      return
    }
    val resolvedUnshuffled = if (unshuffledTracks.isNotEmpty()) unshuffledTracks else tracks
    val resolvedTokens = allocateQueueTokens(tracks.size)
    val resolvedUnshuffledTokens = matchUnshuffledTokens(resolvedUnshuffled, tracks, resolvedTokens)
    val safeIdx = currentIndex.coerceIn(0, tracks.lastIndex)
    val trackDuration = tracks[safeIdx].durationMs
    val rawPos = positionMs.coerceAtLeast(0L)
    val safePos = if (trackDuration > 0L) rawPos.coerceAtMost(trackDuration) else rawPos
    val resolvedStatus = targetStatus
    val effectivePos = if (resolvedStatus == PlaybackStatus.STOPPED) 0L else safePos

    queueTokens = resolvedTokens
    unshuffledQueue = resolvedUnshuffled
    unshuffledTokens = resolvedUnshuffledTokens
    _playbackState.update {
      it.copy(
        queue = tracks,
        currentIndex = safeIdx,
        positionMs = effectivePos,
        status = resolvedStatus,
      )
    }
    resetReplayGainForTrack(tracks[safeIdx])
    gateway.restoreQueueAtPosition(tracks, safeIdx, effectivePos)
    if (resolvedStatus == PlaybackStatus.PLAYING) {
      gateway.play()
      ensurePollingJobs()
    } else {
      positionJob?.cancel()
      positionJob = null
      syncPollingForVisibility()
    }
    scheduleSessionSave(immediate = true)
  }

  override fun enqueueTracks(tracks: List<AudioTrack>) {
    if (tracks.isEmpty()) return
    queueModifiedInSession = true
    var updatedQueue: List<AudioTrack> = emptyList()
    var updatedIndex = -1
    var wasUnindexed = false
    val addedTokens = allocateQueueTokens(tracks.size)
    _playbackState.update { state ->
      val currentTokens = normalizedTokensLocked(state.queue, queueTokens)
      if (unshuffledQueue.isEmpty() && state.queue.isNotEmpty()) {
        unshuffledQueue = state.queue + tracks
        unshuffledTokens = currentTokens + addedTokens
      } else {
        unshuffledQueue = unshuffledQueue + tracks
        unshuffledTokens = normalizedTokensLocked(unshuffledQueue.dropLast(tracks.size), unshuffledTokens) + addedTokens
      }
      val (newQueue, newTokens, newIndex) =
        if (state.shuffle) {
          if (state.queue.isEmpty() || state.currentIndex < 0) {
            val combined = (state.queue + tracks).zip(currentTokens + addedTokens).shuffled(random)
            Triple(combined.map { it.first }, combined.map { it.second }, 0)
          } else {
            val prefixPairs = state.queue.subList(0, state.currentIndex + 1).zip(currentTokens.subList(0, state.currentIndex + 1))
            val tailPairs =
              (state.queue.subList(state.currentIndex + 1, state.queue.size) + tracks)
                .zip(currentTokens.subList(state.currentIndex + 1, currentTokens.size) + addedTokens)
                .shuffled(random)
            val combined = prefixPairs + tailPairs
            Triple(combined.map { it.first }, combined.map { it.second }, state.currentIndex)
          }
        } else {
          val q = state.queue + tracks
          val t = currentTokens + addedTokens
          val idx = if (state.currentIndex < 0) 0 else state.currentIndex
          Triple(q, t, idx)
        }
      queueTokens = newTokens
      wasUnindexed = state.currentIndex < 0
      updatedQueue = newQueue
      updatedIndex = newIndex
      state.copy(queue = newQueue, currentIndex = newIndex)
    }
    if (wasUnindexed && updatedQueue.isNotEmpty()) {
      resetReplayGainForTrack(updatedQueue[updatedIndex].id)
      gateway.setQueue(updatedQueue, updatedIndex, playWhenReady = false)
    } else {
      gateway.syncQueueWithoutInterrupting(updatedQueue, updatedIndex)
    }
    scheduleSessionSave(immediate = true)
  }

  override fun removeIndices(indices: Set<Int>) {
    if (indices.isEmpty()) return
    queueModifiedInSession = true
    filterQueueIndices { it !in indices }
  }

  override fun cropIndices(indices: Set<Int>) {
    if (indices.isEmpty()) return
    queueModifiedInSession = true
    filterQueueIndices { it in indices }
  }

  private fun filterQueueIndices(keepPredicate: (Int) -> Boolean) {
    var newQueue: List<AudioTrack> = emptyList()
    var newIndex = -1
    var newStatus = PlaybackStatus.STOPPED
    var trackReplaced = false

    _playbackState.update { state ->
      val n = state.queue.size
      val currentTokens = normalizedTokensLocked(state.queue, queueTokens)
      val kept = ArrayList<AudioTrack>(n)
      val keptTokens = ArrayList<Long>(n)
      var preservedIndex = -1
      for (i in 0 until n) {
        if (keepPredicate(i)) {
          if (i == state.currentIndex) {
            preservedIndex = kept.size
          }
          kept.add(state.queue[i])
          keptTokens.add(currentTokens[i])
        }
      }
      if (!state.shuffle && unshuffledQueue === state.queue && unshuffledTokens === queueTokens) {
        unshuffledQueue = kept
        unshuffledTokens = keptTokens
      } else {
        val (reconciledTracks, reconciledTokens) =
          reconcileUnshuffledQueueWithTokens(
            originalOrder = unshuffledQueue,
            originalTokens = unshuffledTokens,
            currentQueue = kept,
            currentTokens = keptTokens,
          )
        unshuffledQueue = reconciledTracks
        unshuffledTokens = reconciledTokens
      }
      queueTokens = keptTokens
      if (kept.isEmpty()) {
        newQueue = emptyList()
        newIndex = -1
        newStatus = PlaybackStatus.STOPPED
        trackReplaced = true
        state.copy(
          queue = emptyList(),
          currentIndex = -1,
          positionMs = 0L,
          status = PlaybackStatus.STOPPED,
        )
      } else {
        val resolvedIndex = if (preservedIndex >= 0) preservedIndex else 0
        trackReplaced = preservedIndex < 0
        newQueue = kept
        newIndex = resolvedIndex
        newStatus = state.status
        state.copy(
          queue = kept,
          currentIndex = resolvedIndex,
          positionMs = if (trackReplaced) 0L else state.positionMs,
        )
      }
    }

    pendingShuffledNextIndex = null
    if (newQueue.isEmpty()) {
      gateway.cancelCrossfade()
      positionJob?.cancel()
      positionJob = null
      visualizerJob?.cancel()
      visualizerJob = null
      gateway.resetVisualizer()
      _visualizerFrame.value = VisualizerFrame.SILENT
      parsedReplayGainForCurrentTrack = ReplayGainMetadata.EMPTY
      gateway.clearReplayGainIfEmpty()
      gateway.setQueue(emptyList(), -1, false)
    } else if (trackReplaced) {
      gateway.cancelCrossfade()
      resetReplayGainForTrack(newQueue[newIndex])
      gateway.setQueue(newQueue, newIndex, playWhenReady = newStatus == PlaybackStatus.PLAYING)
    } else {
      gateway.syncQueueWithoutInterrupting(newQueue, newIndex)
    }
    scheduleSessionSave(immediate = true)
  }

  override fun clearQueue() {
    queueModifiedInSession = true
    stop()
    pendingShuffledNextIndex = null
    unshuffledQueue = emptyList()
    queueTokens = emptyList()
    unshuffledTokens = emptyList()
    _playbackState.update { it.copy(queue = emptyList(), currentIndex = -1, positionMs = 0L) }
    parsedReplayGainForCurrentTrack = ReplayGainMetadata.EMPTY
    gateway.clearReplayGainIfEmpty()
    gateway.setQueue(emptyList(), -1, false)
    scheduleSessionSave(immediate = true)
  }

  override fun moveTrack(
    fromIndex: Int,
    toIndex: Int,
  ) {
    queueModifiedInSession = true
    var movedQueue: List<AudioTrack>? = null
    var newIndex = -1
    _playbackState.update { state ->
      if (fromIndex !in state.queue.indices || toIndex !in state.queue.indices || fromIndex == toIndex) {
        return@update state
      }
      val mutable = state.queue.toMutableList()
      val mutableTokens = normalizedTokensLocked(state.queue, queueTokens).toMutableList()
      val moved = mutable.removeAt(fromIndex)
      val movedToken = mutableTokens.removeAt(fromIndex)
      mutable.add(toIndex, moved)
      mutableTokens.add(toIndex, movedToken)
      val adjustedIndex =
        when {
          state.currentIndex == fromIndex -> toIndex
          fromIndex < state.currentIndex && toIndex >= state.currentIndex -> state.currentIndex - 1
          fromIndex > state.currentIndex && toIndex <= state.currentIndex -> state.currentIndex + 1
          else -> state.currentIndex
        }
      movedQueue = mutable
      queueTokens = mutableTokens
      unshuffledQueue = mutable
      unshuffledTokens = mutableTokens
      newIndex = adjustedIndex
      state.copy(queue = mutable, currentIndex = adjustedIndex)
    }
    movedQueue?.let {
      pendingShuffledNextIndex = null
      gateway.syncQueueWithoutInterrupting(it, newIndex)
      scheduleSessionSave(immediate = true)
    }
  }

  override fun moveTracksBy(
    indices: Set<Int>,
    delta: Int,
  ) {
    if (indices.isEmpty() || delta == 0) return
    queueModifiedInSession = true
    val stepDir = if (delta < 0) -1 else 1
    val steps = kotlin.math.abs(delta)
    var movedQueue: List<AudioTrack>? = null
    var newIndex = -1
    _playbackState.update { state ->
      val mutable = state.queue.toMutableList()
      val mutableTokens = normalizedTokensLocked(state.queue, queueTokens).toMutableList()
      var tracked = indices.filter { it in mutable.indices }.sorted()
      if (tracked.isEmpty()) return@update state
      var trackedCurrent = state.currentIndex
      var movedAny = false
      repeat(steps) {
        if (stepDir < 0) {
          if (tracked.first() <= 0) return@repeat
          for (idx in tracked) {
            val prev = mutable[idx - 1]
            mutable[idx - 1] = mutable[idx]
            mutable[idx] = prev
            val prevTok = mutableTokens[idx - 1]
            mutableTokens[idx - 1] = mutableTokens[idx]
            mutableTokens[idx] = prevTok
            trackedCurrent =
              when (trackedCurrent) {
                idx -> idx - 1
                idx - 1 -> idx
                else -> trackedCurrent
              }
          }
          tracked = tracked.map { it - 1 }
          movedAny = true
        } else {
          if (tracked.last() >= mutable.lastIndex) return@repeat
          for (idx in tracked.asReversed()) {
            val next = mutable[idx + 1]
            mutable[idx + 1] = mutable[idx]
            mutable[idx] = next
            val nextTok = mutableTokens[idx + 1]
            mutableTokens[idx + 1] = mutableTokens[idx]
            mutableTokens[idx] = nextTok
            trackedCurrent =
              when (trackedCurrent) {
                idx -> idx + 1
                idx + 1 -> idx
                else -> trackedCurrent
              }
          }
          tracked = tracked.map { it + 1 }
          movedAny = true
        }
      }
      if (!movedAny) return@update state
      movedQueue = mutable
      queueTokens = mutableTokens
      unshuffledQueue = mutable
      unshuffledTokens = mutableTokens
      newIndex = trackedCurrent
      state.copy(queue = mutable, currentIndex = trackedCurrent)
    }
    movedQueue?.let {
      pendingShuffledNextIndex = null
      gateway.syncQueueWithoutInterrupting(it, newIndex)
      scheduleSessionSave(immediate = true)
    }
  }

  override fun sortQueue(order: PlaylistSortOrder) {
    queueModifiedInSession = true
    var updatedQueue: List<AudioTrack> = emptyList()
    var updatedIndex = -1
    _playbackState.update { state ->
      val n = state.queue.size
      val currentTokens = normalizedTokensLocked(state.queue, queueTokens)
      val sorted: List<AudioTrack>
      val sortedTokens: List<Long>
      val newIdx: Int
      if (n <= 1) {
        sorted = state.queue
        sortedTokens = currentTokens
        newIdx = state.currentIndex
      } else {
        val keys =
          Array(n) { i ->
            val track = state.queue[i]
            when (order) {
              PlaylistSortOrder.TITLE -> track.displayLabel.lowercase(Locale.ROOT)
              PlaylistSortOrder.FILENAME -> track.fileName.lowercase(Locale.ROOT)
              PlaylistSortOrder.PATH -> "${track.folderPath}/${track.fileName}".lowercase(Locale.ROOT)
            }
          }
        val orderIndices = Array(n) { it }
        Arrays.sort(orderIndices) { a, b -> keys[a].compareTo(keys[b]) }
        val sortedTracksOut = ArrayList<AudioTrack>(n)
        val sortedTokensOut = ArrayList<Long>(n)
        var trackedCurrentIdx = -1
        for (i in 0 until n) {
          val origIdx = orderIndices[i]
          sortedTracksOut.add(state.queue[origIdx])
          sortedTokensOut.add(currentTokens[origIdx])
          if (origIdx == state.currentIndex && trackedCurrentIdx < 0) {
            trackedCurrentIdx = i
          }
        }
        sorted = sortedTracksOut
        sortedTokens = sortedTokensOut
        newIdx =
          if (state.currentIndex in state.queue.indices) {
            if (trackedCurrentIdx >= 0) trackedCurrentIdx else 0
          } else {
            state.currentIndex
          }
      }
      updatedQueue = sorted
      queueTokens = sortedTokens
      unshuffledQueue = sorted
      unshuffledTokens = sortedTokens
      updatedIndex = newIdx
      state.copy(queue = sorted, currentIndex = newIdx)
    }
    pendingShuffledNextIndex = null
    gateway.syncQueueWithoutInterrupting(updatedQueue, updatedIndex)
    scheduleSessionSave(immediate = true)
  }

  override fun reverseQueue() {
    queueModifiedInSession = true
    var updatedQueue: List<AudioTrack> = emptyList()
    var updatedIndex = -1
    _playbackState.update { state ->
      val currentTokens = normalizedTokensLocked(state.queue, queueTokens)
      val reversed = state.queue.reversed()
      val reversedTokens = currentTokens.reversed()
      val newIdx =
        if (state.currentIndex in state.queue.indices) {
          state.queue.lastIndex - state.currentIndex
        } else {
          state.currentIndex
        }
      updatedQueue = reversed
      queueTokens = reversedTokens
      unshuffledQueue = reversed
      unshuffledTokens = reversedTokens
      updatedIndex = newIdx
      state.copy(queue = reversed, currentIndex = newIdx)
    }
    pendingShuffledNextIndex = null
    gateway.syncQueueWithoutInterrupting(updatedQueue, updatedIndex)
    scheduleSessionSave(immediate = true)
  }

  override fun randomizeQueue() {
    queueModifiedInSession = true
    var updatedQueue: List<AudioTrack>? = null
    var updatedIndex = -1
    _playbackState.update { state ->
      if (state.queue.size <= 1) return@update state
      val currentTokens = normalizedTokensLocked(state.queue, queueTokens)
      val (shuffled, shuffledTokens) = shuffleParallel(state.queue, currentTokens, state.currentIndex)
      updatedQueue = shuffled
      queueTokens = shuffledTokens
      unshuffledQueue = shuffled
      unshuffledTokens = shuffledTokens
      updatedIndex = 0
      state.copy(queue = shuffled, currentIndex = 0)
    }
    updatedQueue?.let {
      pendingShuffledNextIndex = null
      gateway.syncQueueWithoutInterrupting(it, updatedIndex)
      scheduleSessionSave(immediate = true)
    }
  }

  override fun setVolume(volume0To255: Int) {
    val clamped = volume0To255.coerceIn(PlaybackState.MIN_VOLUME, PlaybackState.MAX_VOLUME)
    volumeModifiedInSession = true
    _playbackState.update { it.copy(volume = clamped) }
    if (isSystemSyncActive()) {
      gateway.applyVolume(PlaybackState.MAX_VOLUME)
      lastSentSystemVolumeAtMs = nowMsProvider()
      systemAudioBridge.setStreamVolume0To255(clamped)
    } else {
      deckInternalVolume = clamped
      gateway.applyVolume(clamped)
      persistAsync { preferencesStore.saveVolume(clamped) }
    }
  }

  override fun setBalance(balanceMinus127To127: Int) {
    val clamped = balanceMinus127To127.coerceIn(PlaybackState.MIN_BALANCE, PlaybackState.MAX_BALANCE)
    balanceModifiedInSession = true
    _playbackState.update { it.copy(balance = clamped) }
    gateway.applyBalance(clamped)
    persistAsync { preferencesStore.saveBalance(clamped) }
  }

  /**
   * ADR-007 / ADR-029: Reset internal DSP volume ONLY once per fresh cold launch when playback
   * is STOPPED and [StartupVolumeMode.CLASSIC_80_PERCENT] (or headless test reset) is requested.
   */
  override fun applyColdLaunchVolumeResetIfStopped(defaultVolume: Int) {
    if (coldLaunchResetApplied) return
    coldLaunchResetApplied = true

    val clamped = defaultVolume.coerceIn(PlaybackState.MIN_VOLUME, PlaybackState.MAX_VOLUME)
    deckInternalVolume = clamped
    if (isSystemSyncActive()) {
      gateway.applyVolume(PlaybackState.MAX_VOLUME)
      return
    }

    var applied = false
    _playbackState.update { state ->
      if (state.status == PlaybackStatus.STOPPED) {
        applied = true
        state.copy(volume = clamped)
      } else {
        state
      }
    }
    if (applied) {
      gateway.applyVolume(clamped)
      persistAsync { preferencesStore.saveVolume(clamped) }
    }
  }

  override fun setVolumeKeyMode(mode: VolumeKeyMode) {
    if (volumeKeyMode == mode) return
    volumeKeyMode = mode
    if (isSystemSyncActive()) {
      val sysVol = systemAudioBridge.getStreamVolume0To255()
      _playbackState.update { it.copy(volume = sysVol) }
      gateway.applyVolume(PlaybackState.MAX_VOLUME)
    } else {
      _playbackState.update { it.copy(volume = deckInternalVolume) }
      gateway.applyVolume(deckInternalVolume)
    }
  }

  override fun setPauseOnDisconnect(enabled: Boolean) {
    pauseOnDisconnect = enabled
    gateway.setHandleAudioBecomingNoisy(enabled)
  }

  override fun setAutoResumeOnReconnect(enabled: Boolean) {
    autoResumeOnReconnect = enabled
  }

  override fun setStartupVolumeMode(mode: StartupVolumeMode) {
    startupVolumeMode = mode
  }

  override fun setLowLatencyAudioBuffer(enabled: Boolean) {
    gateway.setLowLatencyAudioBuffer(enabled)
  }

  override fun removeTrackByUri(uriString: String) {
    val trimmed = uriString.trim()
    if (trimmed.isEmpty()) return
    val matchingIndices =
      _playbackState.value.queue.mapIndexedNotNull { idx, track ->
        if (track.uriString == trimmed) idx else null
      }.toSet()
    if (matchingIndices.isNotEmpty()) {
      removeIndices(matchingIndices)
    }
  }

  override fun dismissPlaybackRecoveryNotice() {
    _playbackRecoveryNotice.value = null
  }

  override fun refreshMediaNotification() {
    gateway.refreshMediaNotification()
  }

  override fun setEqEnabled(enabled: Boolean) {
    equalizerModifiedInSession = true
    var nextEq: EqualizerState? = null
    _playbackState.update {
      val updated = it.equalizer.copy(enabled = enabled)
      nextEq = updated
      it.copy(equalizer = updated)
    }
    nextEq?.let { eq ->
      gateway.applyEqualizerState(eq)
      persistAsync { preferencesStore.saveEqualizerState(eq) }
    }
  }

  override fun setEqAutoEnabled(enabled: Boolean) {
    equalizerModifiedInSession = true
    var nextEq: EqualizerState? = null
    _playbackState.update {
      val updated = it.equalizer.copy(autoEnabled = enabled)
      nextEq = updated
      it.copy(equalizer = updated)
    }
    nextEq?.let { eq ->
      persistAsync { preferencesStore.saveEqualizerState(eq) }
    }
  }

  override fun setPreampDb(db: Float) {
    val safeDb = if (db.isFinite()) WinampEqSpec.clampDb(db) else 0f
    equalizerModifiedInSession = true
    var nextEq: EqualizerState? = null
    _playbackState.update {
      val updated = it.equalizer.copy(preampDb = safeDb, activePresetName = "CUSTOM")
      nextEq = updated
      it.copy(equalizer = updated)
    }
    nextEq?.let { eq ->
      gateway.applyEqualizerState(eq)
      persistAsync { preferencesStore.saveEqualizerState(eq) }
    }
  }

  override fun setEqBandDb(
    bandIndex: Int,
    db: Float,
  ) {
    if (bandIndex !in 0 until WinampEqSpec.BAND_COUNT) return
    val safeDb = if (db.isFinite()) WinampEqSpec.clampDb(db) else 0f
    equalizerModifiedInSession = true
    var nextEq: EqualizerState? = null
    _playbackState.update { state ->
      val updatedBands = state.equalizer.bandsDb.toMutableList()
      updatedBands[bandIndex] = safeDb
      val updated = state.equalizer.copy(bandsDb = updatedBands, activePresetName = "CUSTOM")
      nextEq = updated
      state.copy(equalizer = updated)
    }
    nextEq?.let { eq ->
      gateway.applyEqualizerState(eq)
      persistAsync { preferencesStore.saveEqualizerState(eq) }
    }
  }

  override fun setEqBands(bandsDb: List<Float>) {
    if (bandsDb.size != WinampEqSpec.BAND_COUNT) return
    val safeBands = bandsDb.map { if (it.isFinite()) WinampEqSpec.clampDb(it) else 0f }
    equalizerModifiedInSession = true
    var nextEq: EqualizerState? = null
    _playbackState.update { state ->
      val updated = state.equalizer.copy(bandsDb = safeBands, activePresetName = "CUSTOM")
      nextEq = updated
      state.copy(equalizer = updated)
    }
    nextEq?.let { eq ->
      gateway.applyEqualizerState(eq)
      persistAsync { preferencesStore.saveEqualizerState(eq) }
    }
  }

  override fun applyEqPreset(preset: EqPreset) {
    val safePreamp = if (preset.preampDb.isFinite()) WinampEqSpec.clampDb(preset.preampDb) else 0f
    val safeBands = preset.bandsDb.map { if (it.isFinite()) WinampEqSpec.clampDb(it) else 0f }
    equalizerModifiedInSession = true
    var nextEq: EqualizerState? = null
    _playbackState.update { state ->
      val updated =
        state.equalizer.copy(
          preampDb = safePreamp,
          bandsDb = safeBands,
          activePresetName = preset.name,
        )
      nextEq = updated
      state.copy(equalizer = updated)
    }
    nextEq?.let { eq ->
      gateway.applyEqualizerState(eq)
      persistAsync { preferencesStore.saveEqualizerState(eq) }
    }
  }

  override fun toggleShuffle() {
    shuffleModifiedInSession = true
    pendingShuffledNextIndex = null
    var nextShuffle = false
    var updatedQueue: List<AudioTrack>? = null
    var updatedIndex = -1
    _playbackState.update { state ->
      nextShuffle = !state.shuffle
      val currentTokens = normalizedTokensLocked(state.queue, queueTokens)
      if (nextShuffle) {
        unshuffledQueue = state.queue
        unshuffledTokens = currentTokens
        if (state.queue.size > 1) {
          val (shuffled, shuffledTokens) = shuffleParallel(state.queue, currentTokens, state.currentIndex)
          queueTokens = shuffledTokens
          updatedQueue = shuffled
          if (state.currentIndex in state.queue.indices) {
            updatedIndex = 0
            state.copy(shuffle = true, queue = shuffled, currentIndex = 0)
          } else {
            updatedIndex = state.currentIndex
            state.copy(shuffle = true, queue = shuffled)
          }
        } else {
          queueTokens = currentTokens
          state.copy(shuffle = true)
        }
      } else {
        val activeToken = currentTokens.getOrNull(state.currentIndex)
        val (restored, restoredTokens) =
          reconcileUnshuffledQueueWithTokens(
            originalOrder = unshuffledQueue,
            originalTokens = unshuffledTokens,
            currentQueue = state.queue,
            currentTokens = currentTokens,
          )
        val currentId = state.currentTrack?.id
        val tokenIdx = activeToken?.let { restoredTokens.indexOf(it) } ?: -1
        val restoredIdx =
          when {
            tokenIdx >= 0 -> tokenIdx
            currentId != null -> restored.indexOfFirst { it.id == currentId }.let { if (it >= 0) it else 0 }
            else -> state.currentIndex
          }
        unshuffledQueue = restored
        unshuffledTokens = restoredTokens
        queueTokens = restoredTokens
        if (restored.isNotEmpty()) {
          updatedQueue = restored
          updatedIndex = restoredIdx
        }
        state.copy(shuffle = false, queue = restored, currentIndex = restoredIdx)
      }
    }
    updatedQueue?.takeIf { it.isNotEmpty() }?.let { synced ->
      gateway.syncQueueWithoutInterrupting(synced, updatedIndex.coerceAtLeast(0))
    }
    gateway.setShuffleEnabled(nextShuffle)
    persistAsync { preferencesStore.saveShuffle(nextShuffle) }
    if (updatedQueue != null) {
      queueModifiedInSession = true
      scheduleSessionSave(immediate = true)
    }
  }

  private fun shuffleParallel(
    tracks: List<AudioTrack>,
    tokens: List<Long>,
    pinIndex: Int,
  ): Pair<ArrayList<AudioTrack>, ArrayList<Long>> {
    val n = tracks.size
    val outTracks = ArrayList<AudioTrack>(tracks)
    val outTokens = ArrayList<Long>(tokens)
    val startIndex =
      if (pinIndex in 0 until n) {
        if (pinIndex != 0) {
          val pinnedTrack = outTracks[pinIndex]
          val pinnedToken = outTokens[pinIndex]
          outTracks[pinIndex] = outTracks[0]
          outTokens[pinIndex] = outTokens[0]
          outTracks[0] = pinnedTrack
          outTokens[0] = pinnedToken
        }
        1
      } else {
        0
      }
    for (i in n - 1 downTo startIndex + 1) {
      val j = startIndex + random.nextInt(i - startIndex + 1)
      if (j != i) {
        val tmpTrack = outTracks[i]
        val tmpToken = outTokens[i]
        outTracks[i] = outTracks[j]
        outTokens[i] = outTokens[j]
        outTracks[j] = tmpTrack
        outTokens[j] = tmpToken
      }
    }
    return outTracks to outTokens
  }

  private fun allocateQueueTokens(count: Int): List<Long> =
    List(count) { nextQueueToken++ }

  private fun normalizedTokensLocked(
    queue: List<AudioTrack>,
    existingTokens: List<Long>,
  ): List<Long> =
    if (existingTokens.size == queue.size) {
      existingTokens
    } else {
      allocateQueueTokens(queue.size)
    }

  private fun reconcileUnshuffledQueueWithTokens(
    originalOrder: List<AudioTrack>,
    originalTokens: List<Long>,
    currentQueue: List<AudioTrack>,
    currentTokens: List<Long>,
  ): Pair<List<AudioTrack>, List<Long>> {
    if (currentQueue.isEmpty()) return emptyList<AudioTrack>() to emptyList()
    if (originalOrder.isEmpty()) return currentQueue to currentTokens

    val normalizedOrigTokens = normalizedTokensLocked(originalOrder, originalTokens)
    val hashCap = (currentQueue.size * 4) / 3 + 1
    val remainingTokenCounts = HashMap<Long, Int>(hashCap)
    for (token in currentTokens) {
      remainingTokenCounts[token] = (remainingTokenCounts[token] ?: 0) + 1
    }

    val restored = ArrayList<AudioTrack>(currentQueue.size)
    val restoredTokens = ArrayList<Long>(currentQueue.size)

    for (i in originalOrder.indices) {
      val token = normalizedOrigTokens[i]
      val count = remainingTokenCounts[token] ?: 0
      if (count > 0) {
        restored.add(originalOrder[i])
        restoredTokens.add(token)
        remainingTokenCounts[token] = count - 1
      }
    }

    if (restored.size < currentQueue.size) {
      // Fallback for externally recovered or mismatched items using ID order
      val usedTokens = restoredTokens.toHashSet()
      for (i in currentQueue.indices) {
        val token = currentTokens[i]
        if (token !in usedTokens) {
          restored.add(currentQueue[i])
          restoredTokens.add(token)
        }
      }
    }
    return restored to restoredTokens
  }

  override fun cycleRepeatMode() {
    repeatModeModifiedInSession = true
    var nextMode = RepeatMode.OFF
    _playbackState.update { state ->
      nextMode =
        when (state.repeatMode) {
          RepeatMode.OFF -> RepeatMode.ALL
          RepeatMode.ALL -> RepeatMode.ONE
          RepeatMode.ONE -> RepeatMode.OFF
        }
      state.copy(repeatMode = nextMode)
    }
    gateway.setRepeatMode(nextMode)
    persistAsync { preferencesStore.saveRepeatMode(nextMode) }
  }

  override fun toggleTimeDisplayMode() {
    timeDisplayModeModifiedInSession = true
    var nextMode = TimeDisplayMode.ELAPSED
    _playbackState.update { state ->
      nextMode =
        if (state.timeDisplayMode == TimeDisplayMode.ELAPSED) {
          TimeDisplayMode.REMAINING
        } else {
          TimeDisplayMode.ELAPSED
        }
      state.copy(timeDisplayMode = nextMode)
    }
    persistAsync { preferencesStore.saveTimeDisplayMode(nextMode) }
  }

  override fun cycleVisualizerMode() {
    visualizerModeModifiedInSession = true
    var nextMode = VisualizerMode.SPECTRUM
    _playbackState.update { state ->
      nextMode =
        when (state.visualizerMode) {
          VisualizerMode.SPECTRUM -> VisualizerMode.OSCILLOSCOPE
          VisualizerMode.OSCILLOSCOPE ->
            if (AudiophileFeatureFlags.ENABLE_TRUE_PEAK_METERING) {
              VisualizerMode.VU_TRUE_PEAK
            } else {
              VisualizerMode.OFF
            }
          VisualizerMode.VU_TRUE_PEAK -> VisualizerMode.OFF
          VisualizerMode.OFF -> VisualizerMode.SPECTRUM
        }
      state.copy(visualizerMode = nextMode)
    }
    if (nextMode == VisualizerMode.OFF) {
      pushVisualizerConfig()
      visualizerJob?.cancel()
      visualizerJob = null
      gateway.resetVisualizer()
      _visualizerFrame.value = VisualizerFrame.SILENT
    } else if (_playbackState.value.status == PlaybackStatus.PLAYING) {
      pushVisualizerConfig()
      startVisualizerPollingIfNeeded()
    } else {
      pushVisualizerConfig()
    }
    persistAsync { preferencesStore.saveVisualizerMode(nextMode) }
  }

  override fun setUiVisibility(
    isAppForeground: Boolean,
    isDeckVisible: Boolean,
  ) {
    if (closed) return
    val foregroundChanged = this.isAppForeground != isAppForeground
    val changed = foregroundChanged || this.isDeckVisible != isDeckVisible
    if (!changed) return
    this.isAppForeground = isAppForeground
    this.isDeckVisible = isDeckVisible
    pushVisualizerConfig()
    if (foregroundChanged && !isAppForeground) {
      if (sessionStore != null && _playbackState.value.queue.isNotEmpty()) {
        val savePos =
          if (_playbackState.value.status == PlaybackStatus.PLAYING) {
            gateway.currentPositionMs().coerceAtLeast(0L)
          } else {
            _playbackState.value.positionMs
          }
        scheduleSessionSave(immediate = true, overridePositionMs = savePos)
      }
    } else if (foregroundChanged && isAppForeground && _playbackState.value.status == PlaybackStatus.PLAYING) {
      refreshPlaybackPositionNow()
      positionJob?.cancel()
      positionJob = null
    }
    syncPollingForVisibility()
  }

  override fun clearClipIndicator() {
    gateway.clearClipIndicator()
    _visualizerFrame.update { frame ->
      if (frame.clippedSticky) frame.copy(clippedSticky = false) else frame
    }
  }

  override fun setDspSettings(settings: DspSettings) {
    val sanitized = settings.sanitized()
    dspSettingsModifiedInSession = true
    _dspSettings.value = sanitized
    gateway.applyDspSettings(sanitized)
    syncPollingForVisibility()
    persistAsync { preferencesStore.saveDspSettings(sanitized) }
  }

  override fun setParametricEqState(state: ParametricEqState) {
    gateway.applyParametricEqState(state.sanitized())
  }

  override fun setFallbackReplayGain(uriString: String, metadata: ReplayGainMetadata) {
    if (metadata == ReplayGainMetadata.EMPTY) {
      fallbackReplayGainByUri.remove(uriString)
    } else {
      fallbackReplayGainByUri[uriString] = metadata
    }
    val activeTrack = _playbackState.value.currentTrack
    if (activeTrack != null && activeTrack.uriString == uriString) {
      gateway.applyReplayGainMetadata(resolveReplayGainForTrack(activeTrack, parsedReplayGainForCurrentTrack))
    }
  }

  override fun setReplayGainMetadata(
    trackId: String,
    trackGainDb: Float?,
    trackPeak: Float?,
    albumGainDb: Float?,
    albumPeak: Float?,
  ) {
    val overrideMeta =
      ReplayGainMetadata(
        trackGainDb = trackGainDb?.takeIf { it.isFinite() },
        trackPeak = trackPeak?.takeIf { it.isFinite() && it > 0f },
        albumGainDb = albumGainDb?.takeIf { it.isFinite() },
        albumPeak = albumPeak?.takeIf { it.isFinite() && it > 0f },
      )
    explicitReplayGainByTrackId[trackId] = overrideMeta
    val activeTrack = _playbackState.value.currentTrack
    if (activeTrack?.id == trackId) {
      gateway.applyReplayGainMetadata(resolveReplayGainForTrack(activeTrack, parsedReplayGainForCurrentTrack))
    }
  }

  // --- AudioEngineGateway.Listener Callbacks ---

  override fun onPlaybackStatusChanged(
    isPlaying: Boolean,
    isEnded: Boolean,
  ) {
    if (isEnded) {
      handleNaturalTrackEnd()
      return
    }
    val currentStatus = _playbackState.value.status
    if (isPlaying) {
      consecutiveTrackErrorCount = 0
      pausedByOutputDisconnect = false
      lastStatusBecamePausedByGatewayAtMs = 0L
    }
    if (isPlaying && currentStatus != PlaybackStatus.PLAYING) {
      _playbackState.update { it.copy(status = PlaybackStatus.PLAYING) }
      ensurePollingJobs()
    } else if (!isPlaying && currentStatus == PlaybackStatus.PLAYING) {
      lastStatusBecamePausedByGatewayAtMs = nowMsProvider()
      refreshPlaybackPositionNow()
      _playbackState.update { it.copy(status = PlaybackStatus.PAUSED) }
      positionJob?.cancel()
      positionJob = null
      startVisualizerPollingIfNeeded()
      scheduleSessionSave(immediate = true)
    }
  }

  override fun onTrackPlaybackError(
    trackIndex: Int,
    track: AudioTrack?,
    reason: String,
  ) {
    val state = _playbackState.value
    val resolvedIdx =
      if (trackIndex in state.queue.indices) {
        trackIndex
      } else {
        state.currentIndex
      }
    val failedTrack = track ?: state.queue.getOrNull(resolvedIdx) ?: state.currentTrack ?: return
    if (state.queue.size > 1 && consecutiveTrackErrorCount < state.queue.size - 1) {
      consecutiveTrackErrorCount++
      val nextIdx = ((resolvedIdx.coerceAtLeast(0)) + 1) % state.queue.size
      pendingShuffledNextIndex = null
      _playbackState.update {
        it.copy(
          currentIndex = nextIdx,
          positionMs = 0L,
          status = PlaybackStatus.PLAYING,
        )
      }
      resetReplayGainForTrack(state.queue[nextIdx].id)
      gateway.selectTrackAt(nextIdx, playWhenReady = true)
      ensurePollingJobs()
      _playbackRecoveryNotice.value =
        PlaybackRecoveryNotice.MissingTrackSkipped(
          track = failedTrack,
          reason = reason,
          autoSkippedToNext = true,
        )
    } else {
      stop()
      _playbackRecoveryNotice.value =
        PlaybackRecoveryNotice.MissingTrackSkipped(
          track = failedTrack,
          reason = reason,
          autoSkippedToNext = false,
        )
    }
  }

  override fun onGaplessTrackChanged(
    newIndex: Int,
    trackId: String?,
  ) {
    val state = _playbackState.value
    val resolvedIndex =
      when {
        newIndex in state.queue.indices &&
          (trackId == null || state.queue[newIndex].id == trackId) -> newIndex
        trackId != null -> state.queue.indexOfFirst { it.id == trackId }
        else -> -1
      }
    if (resolvedIndex !in state.queue.indices) return
    if (resolvedIndex == state.currentIndex && state.positionMs < 1_000L) {
      // Ensure ReplayGain still resets on RepeatMode.ONE loop or fresh transition.
      resetReplayGainForTrack(state.queue[resolvedIndex].id)
      return
    }
    pendingShuffledNextIndex = null
    _playbackState.update { it.copy(currentIndex = resolvedIndex, positionMs = 0L) }
    resetReplayGainForTrack(state.queue[resolvedIndex].id)
    scheduleSessionSave(immediate = true)
  }

  override fun onAudioFormatUpdated(
    bitrateKbps: Int?,
    sampleRateHz: Int?,
    channelMode: ChannelMode?,
    durationMs: Long?,
  ) {
    _playbackState.update { state ->
      val idx = state.currentIndex
      val track = state.queue.getOrNull(idx) ?: return@update state
      val nextBitrate = bitrateKbps?.takeIf { it > 0 } ?: track.bitrateKbps
      val nextSampleRate = sampleRateHz?.takeIf { it > 0 } ?: track.sampleRateHz
      val nextChannelMode = channelMode ?: track.channelMode
      val nextDuration =
        if (durationMs != null && durationMs > 0L && (track.durationMs <= 0L || durationMs != track.durationMs)) {
          durationMs
        } else {
          track.durationMs
        }

      if (
        nextBitrate == track.bitrateKbps &&
        nextSampleRate == track.sampleRateHz &&
        nextChannelMode == track.channelMode &&
        nextDuration == track.durationMs
      ) {
        return@update state
      }

      val updatedQueue = state.queue.toMutableList()
      updatedQueue[idx] =
        track.copy(
          bitrateKbps = nextBitrate,
          sampleRateHz = nextSampleRate,
          channelMode = nextChannelMode,
          durationMs = nextDuration,
        )
      state.copy(queue = updatedQueue)
    }
  }

  override fun onExtendedFormatUpdated(
    bitDepth: Int?,
    codecLabel: String?,
  ) {
    _playbackState.update { state ->
      val idx = state.currentIndex
      val track = state.queue.getOrNull(idx) ?: return@update state
      val nextDepth = bitDepth?.takeIf { it > 0 } ?: track.bitDepth
      val nextCodec = codecLabel?.takeIf { it.isNotBlank() } ?: track.codecLabel
      if (nextDepth == track.bitDepth && nextCodec == track.codecLabel) {
        return@update state
      }
      val updatedQueue = state.queue.toMutableList()
      updatedQueue[idx] = track.copy(bitDepth = nextDepth, codecLabel = nextCodec)
      state.copy(queue = updatedQueue)
    }
  }

  override fun onUsbDacRouteStatusChanged(status: UsbDacRouteStatus) {
    _usbDacRouteStatus.value = status
  }

  override fun onReplayGainMetadataParsed(
    trackId: String?,
    metadata: ReplayGainMetadata,
  ) {
    val activeTrack = _playbackState.value.currentTrack ?: return
    val activeTrackId = activeTrack.id
    if (trackId != null && trackId != activeTrackId) return

    parsedReplayGainForCurrentTrack = mergeReplayGain(parsedReplayGainForCurrentTrack, metadata)
    gateway.applyReplayGainMetadata(resolveReplayGainForTrack(activeTrack, parsedReplayGainForCurrentTrack))
  }

  override fun onCrossfadeTrackAdvanced(
    newIndex: Int,
    newTrack: AudioTrack,
  ) {
    pendingShuffledNextIndex = null
    val state = _playbackState.value
    val resolvedIndex =
      if (newIndex in state.queue.indices && state.queue[newIndex].id == newTrack.id) {
        newIndex
      } else {
        state.queue.indexOfFirst { it.id == newTrack.id }
      }
    if (resolvedIndex !in state.queue.indices) return
    _playbackState.update {
      it.copy(
        currentIndex = resolvedIndex,
        positionMs = 0L,
        status = PlaybackStatus.PLAYING,
      )
    }
    resetReplayGainForTrack(newTrack.id)
    ensurePollingJobs()
    scheduleSessionSave(immediate = true)
  }

  override fun onRemoteTransportAction(action: RemoteTransportAction) {
    when (action) {
      RemoteTransportAction.PLAY -> play()
      RemoteTransportAction.PAUSE -> pause()
      RemoteTransportAction.STOP -> stop()
      RemoteTransportAction.NEXT -> next()
      RemoteTransportAction.PREVIOUS -> previous()
    }
  }

  override fun onRemoteSeekTo(positionMs: Long) {
    seekTo(positionMs)
  }

  override fun onServiceSnapshotRecovered(snapshot: ServiceRuntimeSnapshot) {
    if (snapshot.status == PlaybackStatus.STOPPED && snapshot.queue.isEmpty()) return
    sessionRecoveredFromRunningService = true
    val recoveredTokens = allocateQueueTokens(snapshot.queue.size)
    val resolvedUnshuffled =
      if (snapshot.unshuffledQueue.isNotEmpty()) snapshot.unshuffledQueue else snapshot.queue
    val resolvedUnshuffledTokens =
      matchUnshuffledTokens(resolvedUnshuffled, snapshot.queue, recoveredTokens)
    queueTokens = recoveredTokens
    unshuffledQueue = resolvedUnshuffled
    unshuffledTokens = resolvedUnshuffledTokens
    val resolvedUiVolume =
      if (isSystemSyncActive()) {
        systemAudioBridge.getStreamVolume0To255()
      } else {
        if (!coldLaunchResetApplied && !volumeModifiedInSession) {
          deckInternalVolume = snapshot.volume
        }
        snapshot.volume
      }
    _dspSettings.value = snapshot.dspSettings.sanitized()
    _playbackState.update { current ->
      current.copy(
        status = snapshot.status,
        queue = snapshot.queue,
        currentIndex = snapshot.currentIndex,
        positionMs = snapshot.positionMs,
        volume = resolvedUiVolume,
        balance = snapshot.balance,
        shuffle = snapshot.shuffle,
        repeatMode = snapshot.repeatMode,
        equalizer = snapshot.equalizer,
      )
    }
    if (snapshot.status == PlaybackStatus.PLAYING) {
      ensurePollingJobs()
    }
    pushVisualizerConfig()
  }

  private fun handleNaturalTrackEnd() {
    val state = _playbackState.value
    if (state.queue.isEmpty()) {
      stop()
      return
    }
    when (state.repeatMode) {
      RepeatMode.ONE -> {
        _playbackState.update { it.copy(positionMs = 0L, status = PlaybackStatus.PLAYING) }
        resetReplayGainForTrack(state.currentTrack?.id)
        gateway.seekTo(0L)
        gateway.play()
        ensurePollingJobs()
        scheduleSessionSave(immediate = true)
      }
      RepeatMode.ALL -> {
        val nextIdx = computeManualNextIndex(state)
        pendingShuffledNextIndex = null
        _playbackState.update {
          it.copy(currentIndex = nextIdx, positionMs = 0L, status = PlaybackStatus.PLAYING)
        }
        resetReplayGainForTrack(state.queue[nextIdx].id)
        gateway.selectTrackAt(nextIdx, playWhenReady = true)
        ensurePollingJobs()
        scheduleSessionSave(immediate = true)
      }
      RepeatMode.OFF -> {
        if (!gateway.managesPlaylistTransitions && state.currentIndex < state.queue.lastIndex) {
          val nextIdx = computeManualNextIndex(state)
          pendingShuffledNextIndex = null
          _playbackState.update {
            it.copy(currentIndex = nextIdx, positionMs = 0L, status = PlaybackStatus.PLAYING)
          }
          resetReplayGainForTrack(state.queue[nextIdx].id)
          gateway.selectTrackAt(nextIdx, playWhenReady = true)
          ensurePollingJobs()
          scheduleSessionSave(immediate = true)
        } else {
          stop()
        }
      }
    }
  }

  private fun computeManualNextIndex(state: PlaybackState): Int {
    if (state.queue.isEmpty()) return -1
    return (state.currentIndex + 1) % state.queue.size
  }

  private fun resolveNextCandidateForCrossfade(state: PlaybackState): CrossfadeController.NextTrackCandidate? {
    pendingShuffledNextIndex = null
    return CrossfadeController.resolveNextCandidate(
      queue = state.queue,
      currentIndex = state.currentIndex,
      repeatMode = state.repeatMode,
      shuffle = false,
      shuffledNextIndex = null,
    )
  }

  private fun resetReplayGainForTrack(trackId: String?) {
    val track = trackId?.let { id -> _playbackState.value.queue.firstOrNull { it.id == id } }
    resetReplayGainForTrack(track)
  }

  private fun resetReplayGainForTrack(track: AudioTrack?) {
    parsedReplayGainForCurrentTrack = ReplayGainMetadata.EMPTY
    gateway.applyReplayGainMetadata(resolveReplayGainForTrack(track, parsedReplayGainForCurrentTrack))
  }

  private fun resolveReplayGainForTrack(
    track: AudioTrack?,
    parsed: ReplayGainMetadata,
  ): ReplayGainMetadata {
    if (track == null) return ReplayGainMetadata.EMPTY
    val fallback = fallbackReplayGainByUri[track.uriString] ?: ReplayGainMetadata.EMPTY
    val explicit = explicitReplayGainByTrackId[track.id]
    return mergeReplayGain(mergeReplayGain(fallback, parsed), explicit)
  }

  private fun AudioEngineGateway.clearReplayGainIfEmpty() {
    applyReplayGainMetadata(ReplayGainMetadata.EMPTY)
  }

  private fun mergeReplayGain(
    base: ReplayGainMetadata,
    override: ReplayGainMetadata?,
  ): ReplayGainMetadata {
    if (override == null) return base
    return ReplayGainMetadata(
      trackGainDb = override.trackGainDb ?: base.trackGainDb,
      trackPeak = override.trackPeak ?: base.trackPeak,
      albumGainDb = override.albumGainDb ?: base.albumGainDb,
      albumPeak = override.albumPeak ?: base.albumPeak,
    )
  }

  private fun ensurePollingJobs() {
    syncPollingForVisibility()
  }

  private fun pushVisualizerConfig() {
    val mode = _playbackState.value.visualizerMode
    val capturePcm = isAppForeground && isDeckVisible && mode != VisualizerMode.OFF
    gateway.applyVisualizerConfig(mode, capturePcm)
  }

  private fun needsBackgroundPositionPolling(): Boolean =
    _dspSettings.value.crossfadeSeconds > 0

  private fun refreshPlaybackPositionNow() {
    val state = _playbackState.value
    val livePos = gateway.currentPositionMs().coerceAtLeast(0L)
    val liveDur = maxOf(state.durationMs, gateway.currentDurationMs()).coerceAtLeast(0L)
    val clampedPos = if (liveDur > 0L) livePos.coerceAtMost(liveDur) else livePos
    if (clampedPos != state.positionMs) {
      _playbackState.update { it.copy(positionMs = clampedPos) }
    }
  }

  private fun syncPollingForVisibility() {
    if (closed) return
    val isPlaying = _playbackState.value.status == PlaybackStatus.PLAYING
    if (!isPlaying) {
      positionJob?.cancel()
      positionJob = null
    } else if (!isAppForeground && !needsBackgroundPositionPolling()) {
      positionJob?.cancel()
      positionJob = null
    } else {
      startPositionPollingIfNeeded()
    }

    val visMode = _playbackState.value.visualizerMode
    if (!isAppForeground || !isDeckVisible || visMode == VisualizerMode.OFF) {
      visualizerJob?.cancel()
      visualizerJob = null
      gateway.resetVisualizer()
      _visualizerFrame.value = VisualizerFrame.SILENT
    } else if (isPlaying) {
      startVisualizerPollingIfNeeded()
    }
  }

  private fun startPositionPollingIfNeeded() {
    if (closed || positionJob?.isActive == true) return
    if (!isAppForeground && !needsBackgroundPositionPolling()) return
    positionJob =
      scope.launch {
        while (isActive && !closed) {
          val state = _playbackState.value
          if (state.status != PlaybackStatus.PLAYING || (!isAppForeground && !needsBackgroundPositionPolling())) {
            break
          }
          val livePos = gateway.currentPositionMs().coerceAtLeast(0L)
          val liveDur =
            maxOf(state.durationMs, gateway.currentDurationMs()).coerceAtLeast(0L)
          val clampedPos = if (liveDur > 0L) livePos.coerceAtMost(liveDur) else livePos
          if (isAppForeground && clampedPos != state.positionMs) {
            _playbackState.update { it.copy(positionMs = clampedPos) }
          }
          if (sessionStore != null &&
            state.queue.isNotEmpty() &&
            nowMsProvider() - lastSessionSavedAtMs >= SESSION_CHECKPOINT_INTERVAL_MS
          ) {
            scheduleSessionSave(immediate = true, overridePositionMs = clampedPos)
          }
          val dsp = _dspSettings.value
          if (dsp.crossfadeSeconds > 0) {
            val nextCandidate = resolveNextCandidateForCrossfade(state)
            gateway.onCrossfadeProgressTick(
              isPlaying = true,
              positionMs = clampedPos,
              durationMs = liveDur,
              currentTrack = state.currentTrack,
              nextCandidate = nextCandidate,
            )
          }
          val nextDelayMs =
            if (!isAppForeground && dsp.crossfadeSeconds > 0 && liveDur > 0L) {
              val remainingMs = (liveDur - clampedPos).coerceAtLeast(0L)
              val triggerWindowMs = dsp.crossfadeSeconds * 1000L + 1_500L
              if (remainingMs > triggerWindowMs) {
                ((remainingMs - triggerWindowMs) / 2L).coerceIn(positionPollIntervalMs, 1_500L)
              } else {
                positionPollIntervalMs
              }
            } else {
              positionPollIntervalMs
            }
          delay(nextDelayMs)
        }
        positionJob = null
      }
  }

  private fun startVisualizerPollingIfNeeded() {
    if (closed || visualizerJob?.isActive == true) return
    if (!isAppForeground || !isDeckVisible || _playbackState.value.visualizerMode == VisualizerMode.OFF) {
      gateway.resetVisualizer()
      _visualizerFrame.value = VisualizerFrame.SILENT
      return
    }
    visualizerJob =
      scope.launch {
        while (isActive && !closed) {
          val state = _playbackState.value
          if (!isAppForeground || !isDeckVisible || state.visualizerMode == VisualizerMode.OFF) {
            gateway.resetVisualizer()
            _visualizerFrame.value = VisualizerFrame.SILENT
            break
          }
          val isPlaying = state.status == PlaybackStatus.PLAYING
          val frame = gateway.readVisualizerFrame(isPlaying)
          _visualizerFrame.value = frame
          if (!isPlaying && frame.hasSilentActivity()) {
            // Auto-park cleanly once decayed so background/tests don't spin idle loops.
            break
          }
          delay(visualizerPollIntervalMs)
        }
        visualizerJob = null
      }
  }

  private fun persistAsync(block: suspend () -> Unit) {
    if (closed) return
    scope.launch { block() }
  }

  private fun scheduleSessionSave(
    immediate: Boolean,
    overridePositionMs: Long? = null,
  ) {
    val store = sessionStore ?: return
    if (closed) return
    val state = _playbackState.value
    pendingSessionSnapshot =
      PlaybackSessionSnapshot(
        queue = state.queue,
        unshuffledQueue =
          if (unshuffledQueue.isNotEmpty() || state.queue.isEmpty()) unshuffledQueue else state.queue,
        currentIndex = state.currentIndex,
        positionMs = (overridePositionMs ?: state.positionMs).coerceAtLeast(0L),
        savedAtEpochMs = nowMsProvider(),
      )
    if (immediate) {
      debounceSessionJob?.cancel()
      debounceSessionJob = null
      triggerSessionWriter(store)
    } else if (debounceSessionJob?.isActive != true) {
      debounceSessionJob =
        scope.launch {
          delay(SESSION_SAVE_DEBOUNCE_MS)
          debounceSessionJob = null
          triggerSessionWriter(store)
        }
    }
  }

  private fun triggerSessionWriter(store: PlaybackSessionStore) {
    if (closed || sessionWriterJob?.isActive == true) return
    sessionWriterJob =
      scope.launch {
        while (!closed) {
          val snap = pendingSessionSnapshot ?: break
          pendingSessionSnapshot = null
          store.save(snap)
          lastSessionSavedAtMs = nowMsProvider()
        }
        sessionWriterJob = null
      }
  }

  internal suspend fun awaitInitialHydration() {
    hydrationJob?.join()
  }

  fun release() {
    close()
  }

  override fun close() {
    if (closed) return
    closed = true
    hydrationJob?.cancel()
    positionJob?.cancel()
    visualizerJob?.cancel()
    debounceSessionJob?.cancel()
    sessionWriterJob?.cancel()
    hydrationJob = null
    positionJob = null
    visualizerJob = null
    debounceSessionJob = null
    sessionWriterJob = null
    pendingSessionSnapshot = null
    gateway.cancelCrossfade()
    gateway.setListener(null)
    gateway.release()
    systemAudioBridge.setVolumeChangeListener(null)
    systemAudioBridge.setOutputRouteListener(null)
    systemAudioBridge.release()
  }

  companion object {
    const val VISUALIZER_POLL_INTERVAL_MS = 16L
    const val POSITION_POLL_INTERVAL_MS = 100L
    const val PREVIOUS_RESTART_THRESHOLD_MS = 3_000L
    const val SYSTEM_VOLUME_ECHO_WINDOW_MS = 350L
    const val SESSION_CHECKPOINT_INTERVAL_MS = 5_000L
    private const val SESSION_SAVE_DEBOUNCE_MS = 250L
    private const val GATEWAY_NOISY_PAUSE_WINDOW_MS = 1_500L

    @JvmOverloads
    fun create(
      context: Context,
      scope: CoroutineScope,
      preferencesStore: DspPreferencesStore = DspPreferencesStore.create(context),
      systemAudioBridge: SystemAudioBridge = AndroidSystemAudioBridge(context),
      sessionStore: PlaybackSessionStore = PlaybackSessionStore.create(context),
    ): Media3AudioEngineController {
      val gateway = ServiceBindingAudioEngineGateway(context.applicationContext)
      return Media3AudioEngineController(
        gateway = gateway,
        preferencesStore = preferencesStore,
        scope = scope,
        systemAudioBridge = systemAudioBridge,
        sessionStore = sessionStore,
      )
    }
  }
}

/**
 * Process-local [AudioEngineGateway] bridging [Media3AudioEngineController] to
 * [DroidAmpPlaybackService.LocalBinder], queueing pre-bind DSP/queue commands safely
 * and adopting running service state on reconnect.
 */
internal class ServiceBindingAudioEngineGateway(
  private val context: Context,
) : AudioEngineGateway, AudioEngineGateway.Listener {

  override val managesPlaylistTransitions: Boolean
    get() = true

  private var controllerListener: AudioEngineGateway.Listener? = null
  private var boundService: DroidAmpPlaybackService? = null
  private var serviceDelegate: AudioEngineGateway? = null
  private var bindRequested = false
  private var released = false

  // Cached latest state for pre-bind calls
  private var pendingDspSettings: DspSettings? = null
  private var pendingEqState: EqualizerState? = null
  private var pendingPeqState: ParametricEqState? = null
  private var pendingIsHeadphoneOrUsbDac: Boolean? = null
  private var pendingVolume: Int? = null
  private var pendingBalance: Int? = null
  private var pendingRepeatMode: RepeatMode? = null
  private var pendingShuffle: Boolean? = null
  private var pendingReplayGain: ReplayGainMetadata? = null
  private var pendingVisualizerConfig: Pair<VisualizerMode, Boolean>? = null
  private var pendingHandleNoisy: Boolean? = null
  private var pendingLowLatencyAudioBuffer: Boolean? = null
  private var pendingQueue: Triple<List<AudioTrack>, Int, Boolean>? = null
  private var pendingRestorePositionMs: Long? = null
  private var pendingSeekMs: Long? = null
  private var pendingPlayRequest = false

  private val serviceConnection =
    object : ServiceConnection {
      override fun onServiceConnected(
        name: ComponentName?,
        service: IBinder?,
      ) {
        val binder = service as? DroidAmpPlaybackService.LocalBinder ?: return
        if (released) return
        val playbackService = binder.service
        val gateway = binder.gateway
        boundService = playbackService
        serviceDelegate = gateway
        gateway.setListener(this@ServiceBindingAudioEngineGateway)

        val snapshot = playbackService.currentRuntimeSnapshot()
        if (snapshot != null && (snapshot.status != PlaybackStatus.STOPPED || snapshot.queue.isNotEmpty())) {
          flushClientNonTransportStateTo(gateway)
          controllerListener?.onServiceSnapshotRecovered(snapshot)
        } else {
          flushPendingStateTo(gateway)
        }
      }

      override fun onServiceDisconnected(name: ComponentName?) {
        serviceDelegate?.setListener(null)
        serviceDelegate = null
        boundService = null
      }
    }

  init {
    ensureBound()
  }

  private fun ensureBound() {
    if (released || bindRequested) return
    val intent =
      Intent(context, DroidAmpPlaybackService::class.java)
        .setAction(DroidAmpPlaybackService.ACTION_LOCAL_BIND)
    bindRequested = runCatching {
      context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }.getOrDefault(false)
  }

  private fun ensureForegroundServiceStarted() {
    // MediaSessionService's MediaNotificationManager promotes the service via
    // startForegroundService() + startForeground() once the registered session starts playing.
    ensureBound()
  }

  private fun flushClientNonTransportStateTo(gateway: AudioEngineGateway) {
    pendingPeqState?.let(gateway::applyParametricEqState)
    pendingIsHeadphoneOrUsbDac?.let(gateway::applyOutputDeviceIsHeadphoneOrUsbDac)
    pendingHandleNoisy?.let(gateway::setHandleAudioBecomingNoisy)
    pendingVisualizerConfig?.let { (mode, capturePcm) ->
      gateway.applyVisualizerConfig(mode, capturePcm)
    }
  }

  private fun flushPendingStateTo(gateway: AudioEngineGateway) {
    pendingDspSettings?.let(gateway::applyDspSettings)
    pendingEqState?.let(gateway::applyEqualizerState)
    pendingVolume?.let(gateway::applyVolume)
    pendingBalance?.let(gateway::applyBalance)
    pendingRepeatMode?.let(gateway::setRepeatMode)
    pendingShuffle?.let(gateway::setShuffleEnabled)
    pendingReplayGain?.let(gateway::applyReplayGainMetadata)
    flushClientNonTransportStateTo(gateway)
    pendingLowLatencyAudioBuffer?.let(gateway::setLowLatencyAudioBuffer)
    pendingQueue?.let { (tracks, startIdx, autoPlay) ->
      if (autoPlay) ensureForegroundServiceStarted()
      val restorePos = pendingRestorePositionMs
      if (!autoPlay && restorePos != null) {
        gateway.restoreQueueAtPosition(tracks, startIdx, restorePos)
      } else {
        gateway.setQueue(tracks, startIdx, autoPlay)
      }
    }
    pendingSeekMs?.let(gateway::seekTo)
    if (pendingPlayRequest) {
      ensureForegroundServiceStarted()
      gateway.play()
    }
    pendingQueue = null
    pendingRestorePositionMs = null
    pendingSeekMs = null
    pendingPlayRequest = false
  }

  override fun setListener(listener: AudioEngineGateway.Listener?) {
    controllerListener = listener
  }

  override fun setQueue(
    tracks: List<AudioTrack>,
    startIndex: Int,
    playWhenReady: Boolean,
  ) {
    if (playWhenReady && tracks.isNotEmpty()) {
      ensureForegroundServiceStarted()
    }
    val delegate = serviceDelegate
    if (delegate != null) {
      delegate.setQueue(tracks, startIndex, playWhenReady)
    } else {
      pendingQueue = Triple(tracks, startIndex, playWhenReady)
      pendingRestorePositionMs = null
      pendingSeekMs = null
      pendingPlayRequest = false
      ensureBound()
    }
  }

  override fun restoreQueueAtPosition(
    tracks: List<AudioTrack>,
    startIndex: Int,
    positionMs: Long,
  ) {
    val delegate = serviceDelegate
    if (delegate != null) {
      delegate.restoreQueueAtPosition(tracks, startIndex, positionMs)
    } else {
      pendingQueue = Triple(tracks, startIndex, false)
      pendingRestorePositionMs = positionMs.coerceAtLeast(0L)
      pendingSeekMs = null
      pendingPlayRequest = false
      ensureBound()
    }
  }

  override fun syncQueueWithoutInterrupting(
    tracks: List<AudioTrack>,
    currentIndex: Int,
  ) {
    val delegate = serviceDelegate
    if (delegate != null) {
      delegate.syncQueueWithoutInterrupting(tracks, currentIndex)
    } else {
      val preserveAutoPlay = pendingQueue?.third == true && tracks.isNotEmpty()
      pendingQueue = Triple(tracks, currentIndex, preserveAutoPlay)
    }
  }

  override fun selectTrackAt(
    index: Int,
    playWhenReady: Boolean,
  ) {
    if (playWhenReady) ensureForegroundServiceStarted()
    serviceDelegate?.selectTrackAt(index, playWhenReady) ?: run {
      pendingQueue = pendingQueue?.let { Triple(it.first, index, playWhenReady) }
      pendingRestorePositionMs = null
      pendingPlayRequest = playWhenReady
      ensureBound()
    }
  }

  override fun play() {
    ensureForegroundServiceStarted()
    serviceDelegate?.play() ?: run {
      pendingPlayRequest = true
      ensureBound()
    }
  }

  override fun pause() {
    pendingPlayRequest = false
    serviceDelegate?.pause()
  }

  override fun stop() {
    pendingPlayRequest = false
    serviceDelegate?.stop()
  }

  override fun seekTo(positionMs: Long) {
    serviceDelegate?.seekTo(positionMs) ?: run {
      pendingSeekMs = positionMs
    }
  }

  override fun setRepeatMode(mode: RepeatMode) {
    pendingRepeatMode = mode
    serviceDelegate?.setRepeatMode(mode)
  }

  override fun setShuffleEnabled(enabled: Boolean) {
    pendingShuffle = enabled
    serviceDelegate?.setShuffleEnabled(enabled)
  }

  override fun applyDspSettings(settings: DspSettings) {
    pendingDspSettings = settings
    serviceDelegate?.applyDspSettings(settings)
  }

  override fun applyEqualizerState(state: EqualizerState) {
    pendingEqState = state
    serviceDelegate?.applyEqualizerState(state)
  }

  override fun applyParametricEqState(state: ParametricEqState) {
    pendingPeqState = state
    serviceDelegate?.applyParametricEqState(state)
  }

  override fun applyOutputDeviceIsHeadphoneOrUsbDac(isHeadphoneOrUsbDac: Boolean) {
    pendingIsHeadphoneOrUsbDac = isHeadphoneOrUsbDac
    serviceDelegate?.applyOutputDeviceIsHeadphoneOrUsbDac(isHeadphoneOrUsbDac)
  }

  override fun applyVolume(volume0To255: Int) {
    pendingVolume = volume0To255
    serviceDelegate?.applyVolume(volume0To255)
  }

  override fun applyBalance(balanceMinus127To127: Int) {
    pendingBalance = balanceMinus127To127
    serviceDelegate?.applyBalance(balanceMinus127To127)
  }

  override fun applyReplayGainMetadata(metadata: ReplayGainMetadata) {
    pendingReplayGain = metadata
    serviceDelegate?.applyReplayGainMetadata(metadata)
  }

  override fun readVisualizerFrame(isPlaying: Boolean): VisualizerFrame =
    serviceDelegate?.readVisualizerFrame(isPlaying) ?: VisualizerFrame.SILENT

  override fun applyVisualizerConfig(
    mode: VisualizerMode,
    capturePcm: Boolean,
  ) {
    pendingVisualizerConfig = mode to capturePcm
    serviceDelegate?.applyVisualizerConfig(mode, capturePcm)
  }

  override fun resetVisualizer() {
    serviceDelegate?.resetVisualizer()
  }

  override fun clearClipIndicator() {
    serviceDelegate?.clearClipIndicator()
  }

  override fun currentPositionMs(): Long =
    serviceDelegate?.currentPositionMs() ?: pendingSeekMs ?: pendingRestorePositionMs ?: 0L

  override fun currentDurationMs(): Long = serviceDelegate?.currentDurationMs() ?: 0L

  override fun onCrossfadeProgressTick(
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    currentTrack: AudioTrack?,
    nextCandidate: CrossfadeController.NextTrackCandidate?,
  ) {
    serviceDelegate?.onCrossfadeProgressTick(
      isPlaying = isPlaying,
      positionMs = positionMs,
      durationMs = durationMs,
      currentTrack = currentTrack,
      nextCandidate = nextCandidate,
    )
  }

  override fun cancelCrossfade() {
    serviceDelegate?.cancelCrossfade()
  }

  override fun setHandleAudioBecomingNoisy(enabled: Boolean) {
    pendingHandleNoisy = enabled
    serviceDelegate?.setHandleAudioBecomingNoisy(enabled)
  }

  override fun setLowLatencyAudioBuffer(enabled: Boolean) {
    pendingLowLatencyAudioBuffer = enabled
    serviceDelegate?.setLowLatencyAudioBuffer(enabled)
  }

  override fun refreshMediaNotification() {
    serviceDelegate?.refreshMediaNotification()
  }

  override fun release() {
    if (released) return
    released = true
    serviceDelegate?.setListener(null)
    serviceDelegate = null
    boundService = null
    if (bindRequested) {
      runCatching { context.unbindService(serviceConnection) }
      bindRequested = false
    }
  }

  // Forward callbacks from service delegate -> Media3AudioEngineController
  override fun onPlaybackStatusChanged(isPlaying: Boolean, isEnded: Boolean) {
    controllerListener?.onPlaybackStatusChanged(isPlaying, isEnded)
  }

  override fun onGaplessTrackChanged(newIndex: Int, trackId: String?) {
    controllerListener?.onGaplessTrackChanged(newIndex, trackId)
  }

  override fun onAudioFormatUpdated(
    bitrateKbps: Int?,
    sampleRateHz: Int?,
    channelMode: ChannelMode?,
    durationMs: Long?,
  ) {
    controllerListener?.onAudioFormatUpdated(bitrateKbps, sampleRateHz, channelMode, durationMs)
  }

  override fun onExtendedFormatUpdated(bitDepth: Int?, codecLabel: String?) {
    controllerListener?.onExtendedFormatUpdated(bitDepth, codecLabel)
  }

  override fun onUsbDacRouteStatusChanged(status: UsbDacRouteStatus) {
    controllerListener?.onUsbDacRouteStatusChanged(status)
  }

  override fun onReplayGainMetadataParsed(trackId: String?, metadata: ReplayGainMetadata) {
    controllerListener?.onReplayGainMetadataParsed(trackId, metadata)
  }

  override fun onCrossfadeTrackAdvanced(newIndex: Int, newTrack: AudioTrack) {
    controllerListener?.onCrossfadeTrackAdvanced(newIndex, newTrack)
  }

  override fun onRemoteTransportAction(action: RemoteTransportAction) {
    controllerListener?.onRemoteTransportAction(action)
  }

  override fun onRemoteSeekTo(positionMs: Long) {
    controllerListener?.onRemoteSeekTo(positionMs)
  }

  override fun onTrackPlaybackError(trackIndex: Int, track: AudioTrack?, reason: String) {
    controllerListener?.onTrackPlaybackError(trackIndex, track, reason)
  }
}
