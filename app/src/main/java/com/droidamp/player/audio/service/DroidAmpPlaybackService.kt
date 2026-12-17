package com.droidamp.player.audio.service

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.droidamp.player.MainActivity
import com.droidamp.player.R
import com.droidamp.player.audio.audiophile.AndroidUsbDacAudioRouter
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.ParametricEqStore
import com.droidamp.player.audio.audiophile.UsbDacAudioRouter
import com.droidamp.player.audio.audiophile.UsbDacRouteStatus
import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.audio.dsp.ReplayGainTagParser
import com.droidamp.player.diagnostics.DroidAmpDiagnostics
import com.droidamp.player.interop.FileByteStoreGateway
import com.droidamp.player.storage.AudioBufferMode
import com.droidamp.player.storage.AudioMetadataExtractor
import com.droidamp.player.storage.AppPreferences
import com.droidamp.player.storage.AppPreferencesStore
import com.droidamp.player.storage.StartupVolumeMode
import com.droidamp.player.storage.VolumeKeyMode
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ChannelMode
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.domain.model.RepeatMode
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.domain.model.VisualizerMode
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

internal data class ColdPlaybackConfiguration(
  val dspSettings: DspSettings,
  val equalizer: EqualizerState,
  val parametricEq: ParametricEqState,
  val volume: Int,
  val balance: Int,
  val repeatMode: RepeatMode,
  val shuffle: Boolean,
  val handleAudioBecomingNoisy: Boolean,
  val lowLatencyAudioBuffer: Boolean,
)

internal fun resolveColdPlaybackConfiguration(
  dspSnapshot: DspPreferencesSnapshot,
  appPrefs: AppPreferences,
  parametricEq: ParametricEqState,
): ColdPlaybackConfiguration {
  val safeAppPrefs = appPrefs.sanitized()
  val resolvedVolume =
    if (safeAppPrefs.volumeKeyMode == VolumeKeyMode.SYNC_SYSTEM) {
      PlaybackState.MAX_VOLUME
    } else {
      when (safeAppPrefs.startupVolumeMode) {
        StartupVolumeMode.REMEMBER_LAST ->
          dspSnapshot.volume.coerceIn(PlaybackState.MIN_VOLUME, PlaybackState.MAX_VOLUME)
        StartupVolumeMode.CLASSIC_80_PERCENT -> PlaybackState.DEFAULT_COLD_LAUNCH_VOLUME
      }
    }
  return ColdPlaybackConfiguration(
    dspSettings = dspSnapshot.dspSettings.sanitized(),
    equalizer = dspSnapshot.equalizer,
    parametricEq = parametricEq.sanitized(),
    volume = resolvedVolume,
    balance = dspSnapshot.balance.coerceIn(PlaybackState.MIN_BALANCE, PlaybackState.MAX_BALANCE),
    repeatMode = dspSnapshot.repeatMode,
    shuffle = dspSnapshot.shuffle,
    handleAudioBecomingNoisy = safeAppPrefs.pauseOnDisconnect,
    lowLatencyAudioBuffer = safeAppPrefs.audioBufferMode == AudioBufferMode.LOW_LATENCY,
  )
}

/**
 * Foreground Media3 [MediaSessionService] hosting dual [ExoPlayer] decks (each with its own
 * [DroidAmpDspChain] for SPSC ring-buffer safety), equal-power crossfade + gapless playback,
 * system-surface-only [MediaMetadata] + artwork extraction, and live decoded format/ReplayGain
 * telemetry.
 */
@OptIn(UnstableApi::class)
class DroidAmpPlaybackService : MediaSessionService() {

  inner class LocalBinder : Binder() {
    val service: DroidAmpPlaybackService get() = this@DroidAmpPlaybackService
    val gateway: AudioEngineGateway get() = serviceGateway
  }

  private val localBinder = LocalBinder()
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  private lateinit var artworkExtractor: SystemArtworkExtractor
  private lateinit var chain0: DroidAmpDspChain
  private lateinit var chain1: DroidAmpDspChain
  private lateinit var player0: ExoPlayer
  private lateinit var player1: ExoPlayer
  private lateinit var deck0: ExoCrossfadeDeck
  private lateinit var deck1: ExoCrossfadeDeck
  private lateinit var crossfadeController: CrossfadeController
  private lateinit var forwardingPlayer: WinampForwardingPlayer
  private lateinit var usbDacRouter: UsbDacAudioRouter
  private lateinit var playbackSessionStore: PlaybackSessionStore
  private var mediaSession: MediaSession? = null

  private val musicAudioAttributes: AudioAttributes =
    AudioAttributes.Builder()
      .setUsage(C.USAGE_MEDIA)
      .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
      .build()

  @Volatile
  private var activeDeckId: Int = 0

  private var gatewayListener: AudioEngineGateway.Listener? = null
  private var currentTracks: List<AudioTrack> = emptyList()
  private var resumedUnshuffledTracks: List<AudioTrack> = emptyList()
  private var currentMediaItems: List<MediaItem> = emptyList()
  private var currentDspSettings: DspSettings = DspSettings()
  private var currentEqualizerState: EqualizerState = EqualizerState()
  private var currentParametricEqState: ParametricEqState = ParametricEqState()
  private var currentVolume: Int = PlaybackState.DEFAULT_COLD_LAUNCH_VOLUME
  private var currentBalance: Int = 0
  private var currentRepeatMode: RepeatMode = RepeatMode.OFF
  private var currentShuffle: Boolean = false
  private var currentLowLatencyAudioBuffer: Boolean = true
  private var currentHandleAudioBecomingNoisy: Boolean = true
  private var currentVisualizerMode: VisualizerMode = VisualizerMode.SPECTRUM
  private var currentCapturePcmForVisualizer: Boolean = true
  private var currentReplayGain: ReplayGainMetadata = ReplayGainMetadata.EMPTY
  private var currentIsHeadphoneOrUsbDac: Boolean = false
  private var currentBitPerfectActive: Boolean = false
  private var currentSampleRateHz: Int = 44_100
  private var currentBitDepth: Int = 0
  private var currentChannelCount: Int = 2

  private var hasClientDspSettings: Boolean = false
  private var hasClientEqState: Boolean = false
  private var hasClientPeqState: Boolean = false
  private var hasClientVolume: Boolean = false
  private var hasClientBalance: Boolean = false
  private var hasClientRepeatMode: Boolean = false
  private var hasClientShuffle: Boolean = false
  private var hasClientHandleNoisy: Boolean = false
  private var hasClientLowLatency: Boolean = false
  private val persistedHydrationDeferred = CompletableDeferred<Unit>()

  private var artworkJob: Job? = null
  @Volatile
  private var standbyNeedsQueueResync: Boolean = false
  private var incomingCrossfadeTargetIndex: Int = -1
  private var incomingCrossfadeTargetTrack: AudioTrack? = null
  private var standbyParsedReplayGain: ReplayGainMetadata = ReplayGainMetadata.EMPTY

  private val mainHandler = Handler(Looper.getMainLooper())
  private val serviceGateway = ServiceGatewayImpl()

  private inline fun runOnMainThread(crossinline action: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      action()
    } else {
      mainHandler.post { action() }
    }
  }

  override fun onCreate() {
    super.onCreate()
    DroidAmpDiagnostics.install(applicationContext)
    artworkExtractor = SystemArtworkExtractor(this)
    usbDacRouter = AndroidUsbDacAudioRouter(this)
    playbackSessionStore = PlaybackSessionStore.create(applicationContext)

    chain0 = buildConfiguredDspChain(includeActiveReplayGain = true)
    chain1 = buildConfiguredDspChain(includeActiveReplayGain = false)

    player0 = buildExoPlayer(chain0, handleAudioFocus = true)
    player1 = buildExoPlayer(chain1, handleAudioFocus = false)

    attachDeckListeners(deckId = 0, player = player0)
    attachDeckListeners(deckId = 1, player = player1)

    deck0 = ExoCrossfadeDeck(deckId = 0)
    deck1 = ExoCrossfadeDeck(deckId = 1)

    crossfadeController =
      CrossfadeController(
        initialActiveDeck = deck0,
        initialStandbyDeck = deck1,
        scope = serviceScope,
        listener =
          object : CrossfadeController.Listener {
            override fun onCrossfadeStarted(
              incomingDeckId: Int,
              fromTrack: AudioTrack,
              toTrack: AudioTrack,
              toIndex: Int,
            ) {
              // Reset incoming standby tracking and stale ReplayGain before prepareTrack() runs.
              standbyParsedReplayGain = ReplayGainMetadata.EMPTY
              standbyNeedsQueueResync = false
              incomingCrossfadeTargetIndex = toIndex
              incomingCrossfadeTargetTrack = toTrack
              chainForDeck(incomingDeckId).clearReplayGainMetadata()
            }

            override fun onCrossfadeCompleted(
              newActiveDeckId: Int,
              newStandbyDeckId: Int,
              newTrack: AudioTrack,
              newIndex: Int,
            ) {
              val targetTrack = incomingCrossfadeTargetTrack
              val resolvedNewIndex =
                when {
                  targetTrack != null &&
                    incomingCrossfadeTargetIndex in currentTracks.indices &&
                    currentTracks[incomingCrossfadeTargetIndex].id == targetTrack.id ->
                    incomingCrossfadeTargetIndex
                  incomingCrossfadeTargetIndex in currentTracks.indices &&
                    currentTracks[incomingCrossfadeTargetIndex].id == newTrack.id ->
                    incomingCrossfadeTargetIndex
                  else ->
                    currentTracks.indexOfFirst { it.id == newTrack.id }.let { if (it >= 0) it else newIndex }
                }
              val needsResync = standbyNeedsQueueResync
              val cachedStandbyRg = standbyParsedReplayGain
              standbyNeedsQueueResync = false
              incomingCrossfadeTargetIndex = -1
              incomingCrossfadeTargetTrack = null
              standbyParsedReplayGain = ReplayGainMetadata.EMPTY

              activeDeckId = newActiveDeckId
              val newActivePlayer = playerForDeck(newActiveDeckId)
              val newStandbyPlayer = playerForDeck(newStandbyDeckId)

              newStandbyPlayer.setAudioAttributes(musicAudioAttributes, false)
              newActivePlayer.setAudioAttributes(musicAudioAttributes, true)
              newActivePlayer.repeatMode = toMedia3RepeatMode(currentRepeatMode)
              // DroidAmp owns deterministic queue-order shuffle; keep ExoPlayer linear.
              newActivePlayer.shuffleModeEnabled = false

              if (needsResync && currentMediaItems.isNotEmpty() && resolvedNewIndex in currentMediaItems.indices) {
                splicePlayerQueueAroundCurrent(
                  player = newActivePlayer,
                  tracks = currentTracks,
                  mediaItems = currentMediaItems,
                  targetIndex = resolvedNewIndex,
                )
              }

              forwardingPlayer.swapDelegate(newActivePlayer)
              refreshSystemMediaMetadata(newTrack)
              gatewayListener?.onCrossfadeTrackAdvanced(resolvedNewIndex, newTrack)
              if (cachedStandbyRg != ReplayGainMetadata.EMPTY) {
                gatewayListener?.onReplayGainMetadataParsed(newTrack.id, cachedStandbyRg)
              }
              emitFormatTelemetry(newActivePlayer.audioFormat, newActivePlayer.duration)
              for (group in newActivePlayer.currentTracks.groups) {
                if (group.type == C.TRACK_TYPE_AUDIO && group.isSelected) {
                  for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                      val format = group.getTrackFormat(i)
                      emitFormatTelemetry(format, newActivePlayer.duration)
                      emitReplayGainFromMetadata(format.metadata, newTrack.id)
                      break
                    }
                  }
                  break
                }
              }
            }
          },
      )

    forwardingPlayer = WinampForwardingPlayer(player0)

    val notificationProvider =
      DefaultMediaNotificationProvider.Builder(this)
        .setChannelId(NOTIFICATION_CHANNEL_ID)
        .setChannelName(R.string.app_name)
        .setNotificationId(NOTIFICATION_ID)
        .build()
        .apply {
          setSmallIcon(R.drawable.ic_stat_droidamp)
        }
    setMediaNotificationProvider(notificationProvider)

    val launchIntent =
      Intent(this, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      }
    val sessionActivity =
      PendingIntent.getActivity(
        this,
        0,
        launchIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val createdSession =
      MediaSession.Builder(this, forwardingPlayer)
        .setId(MEDIA_SESSION_ID)
        .setSessionActivity(sessionActivity)
        .setCallback(DroidAmpMediaSessionCallback())
        .build()
    mediaSession = createdSession
    addSession(createdSession)
    hydratePersistedAudioPreferencesAsync()
  }

  private fun hydratePersistedAudioPreferencesAsync() {
    serviceScope.launch {
      try {
        val loaded =
          withContext(Dispatchers.IO) {
            val dspSnapshot = DspPreferencesStore.create(applicationContext).loadSnapshot()
            val appPrefs = AppPreferencesStore.create(applicationContext).loadPreferences()
            val peqStore =
              ParametricEqStore(
                gateway = FileByteStoreGateway { File(applicationContext.filesDir, "audiophile") },
                ioDispatcher = Dispatchers.IO,
              )
            peqStore.ensureLoaded()
            resolveColdPlaybackConfiguration(
              dspSnapshot = dspSnapshot,
              appPrefs = appPrefs,
              parametricEq = peqStore.activeState.value,
            )
          }

        if (!hasClientDspSettings) {
          currentDspSettings = loaded.dspSettings
          chain0.applyDspSettings(loaded.dspSettings)
          chain1.applyDspSettings(loaded.dspSettings)
          crossfadeController.updateSettings(effectiveCrossfadeDspSettings())
        }
        if (!hasClientEqState) {
          currentEqualizerState = loaded.equalizer
          chain0.applyEqualizerState(loaded.equalizer)
          chain1.applyEqualizerState(loaded.equalizer)
        }
        if (!hasClientPeqState) {
          currentParametricEqState = loaded.parametricEq
          chain0.applyParametricEqState(loaded.parametricEq)
          chain1.applyParametricEqState(loaded.parametricEq)
        }
        if (!hasClientVolume) {
          currentVolume = loaded.volume
          chain0.setVolume(loaded.volume)
          chain1.setVolume(loaded.volume)
        }
        if (!hasClientBalance) {
          currentBalance = loaded.balance
          chain0.setBalance(loaded.balance)
          chain1.setBalance(loaded.balance)
        }
        if (!hasClientRepeatMode) {
          currentRepeatMode = loaded.repeatMode
          val m3Mode = toMedia3RepeatMode(loaded.repeatMode)
          player0.repeatMode = m3Mode
          player1.repeatMode = m3Mode
        }
        if (!hasClientShuffle) {
          currentShuffle = loaded.shuffle
          player0.shuffleModeEnabled = false
          player1.shuffleModeEnabled = false
        }
        if (!hasClientHandleNoisy) {
          currentHandleAudioBecomingNoisy = loaded.handleAudioBecomingNoisy
          player0.setHandleAudioBecomingNoisy(loaded.handleAudioBecomingNoisy)
          player1.setHandleAudioBecomingNoisy(loaded.handleAudioBecomingNoisy)
        }
        if (!hasClientLowLatency && currentLowLatencyAudioBuffer != loaded.lowLatencyAudioBuffer) {
          currentLowLatencyAudioBuffer = loaded.lowLatencyAudioBuffer
          if (player0.mediaItemCount == 0 && player1.mediaItemCount == 0) {
            rebuildAudioDecksPreservingPlayback()
          }
        }
        if (!hasClientDspSettings) {
          refreshUsbDacRoute()
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (t: Throwable) {
        DroidAmpDiagnostics.recordBreadcrumb(
          "AUDIO_SVC",
          "Cold preference hydration failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}",
        )
      } finally {
        persistedHydrationDeferred.complete(Unit)
      }
    }
  }

  override fun onBind(intent: Intent?): IBinder? {
    if (intent?.action == ACTION_LOCAL_BIND) {
      return localBinder
    }
    return super.onBind(intent)
  }

  override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
    mediaSession

  override fun onTaskRemoved(rootIntent: Intent?) {
    checkpointSessionPositionAsync()
    val player = activePlayer()
    if (!player.playWhenReady || player.mediaItemCount == 0) {
      stopSelf()
    }
  }

  override fun onDestroy() {
    checkpointSessionPositionAsync()
    artworkJob?.cancel()
    cancelActiveCrossfade()
    if (::usbDacRouter.isInitialized) {
      usbDacRouter.clearPreferredRoute()
    }
    mediaSession?.run {
      runCatching { removeSession(this) }
      release()
      mediaSession = null
    }
    player0.release()
    player1.release()
    serviceScope.cancel()
    super.onDestroy()
  }

  internal fun currentRuntimeSnapshot(): ServiceRuntimeSnapshot? {
    if (currentTracks.isEmpty()) return null
    val player = activePlayer()
    val status =
      when {
        player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING ->
          PlaybackStatus.PLAYING
        player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING ->
          PlaybackStatus.PAUSED
        else -> PlaybackStatus.STOPPED
      }
    return ServiceRuntimeSnapshot(
      status = status,
      queue = currentTracks,
      currentIndex = player.currentMediaItemIndex.coerceIn(0, currentTracks.lastIndex),
      positionMs = player.currentPosition.coerceAtLeast(0L),
      volume = currentVolume,
      balance = currentBalance,
      shuffle = currentShuffle,
      repeatMode = currentRepeatMode,
      equalizer = currentEqualizerState,
      dspSettings = currentDspSettings,
      unshuffledQueue = resumedUnshuffledTracks.ifEmpty { currentTracks },
    )
  }

  private fun buildExoPlayer(
    dspChain: DroidAmpDspChain,
    handleAudioFocus: Boolean,
  ): ExoPlayer =
    ExoPlayer.Builder(
      this,
      DroidAmpAudioRenderersFactory(
        context = this,
        dspChain = dspChain,
        lowLatencyPcmBuffer = currentLowLatencyAudioBuffer,
        bitPerfectBypass = currentBitPerfectActive,
      ),
    )
      .setAudioAttributes(musicAudioAttributes, handleAudioFocus)
      .setHandleAudioBecomingNoisy(currentHandleAudioBecomingNoisy)
      .setWakeMode(C.WAKE_MODE_LOCAL)
      .setPauseAtEndOfMediaItems(false)
      .build()

  private fun buildConfiguredDspChain(includeActiveReplayGain: Boolean): DroidAmpDspChain =
    DroidAmpDspChain().apply {
      setBitPerfectBypass(currentBitPerfectActive)
      setOutputDeviceIsHeadphoneOrUsbDac(currentIsHeadphoneOrUsbDac)
      applyDspSettings(currentDspSettings)
      applyEqualizerState(currentEqualizerState)
      applyParametricEqState(currentParametricEqState)
      setVolume(currentVolume)
      setBalance(currentBalance)
      setVisualizerConfig(currentVisualizerMode, currentCapturePcmForVisualizer)
      if (includeActiveReplayGain) {
        setReplayGainMetadata(currentReplayGain)
      }
    }

  private fun rebuildAudioDecksPreservingPlayback() {
    val oldActive = activePlayer()
    val wasPlaying =
      oldActive.playWhenReady &&
        oldActive.playbackState != Player.STATE_IDLE &&
        oldActive.playbackState != Player.STATE_ENDED
    val wasPaused =
      !wasPlaying &&
        (oldActive.playbackState == Player.STATE_READY ||
          oldActive.playbackState == Player.STATE_BUFFERING)
    val savedIdx = oldActive.currentMediaItemIndex
    val savedPosMs = oldActive.currentPosition.coerceAtLeast(0L)

    cancelActiveCrossfade()

    val targetActiveDeckId = crossfadeController.activeDeck.deckId
    activeDeckId = targetActiveDeckId

    val old0 = player0
    val old1 = player1

    // Construct fresh DSP chains so async old0/old1.release() resetting old AudioProcessors
    // cannot clear the new decks' VisualizerTapProcessor / EQ / limiter state.
    chain0 = buildConfiguredDspChain(includeActiveReplayGain = targetActiveDeckId == 0)
    chain1 = buildConfiguredDspChain(includeActiveReplayGain = targetActiveDeckId == 1)

    player0 = buildExoPlayer(chain0, handleAudioFocus = targetActiveDeckId == 0)
    player1 = buildExoPlayer(chain1, handleAudioFocus = targetActiveDeckId == 1)
    attachDeckListeners(deckId = 0, player = player0)
    attachDeckListeners(deckId = 1, player = player1)

    val m3Repeat = toMedia3RepeatMode(currentRepeatMode)
    player0.repeatMode = m3Repeat
    player1.repeatMode = m3Repeat
    player0.shuffleModeEnabled = false
    player1.shuffleModeEnabled = false

    val newActive = activePlayer()
    forwardingPlayer.swapDelegate(newActive)
    old0.release()
    old1.release()

    if (currentMediaItems.isNotEmpty()) {
      val safeIdx = savedIdx.coerceIn(0, currentMediaItems.lastIndex)
      newActive.setMediaItems(currentMediaItems, safeIdx, savedPosMs)
      if (wasPlaying || wasPaused) {
        newActive.prepare()
        newActive.playWhenReady = wasPlaying
      }
      refreshSystemMediaMetadata(currentTracks[safeIdx])
    }
  }

  private fun attachDeckListeners(
    deckId: Int,
    player: ExoPlayer,
  ) {
    player.addListener(
      object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
          if (deckId != activeDeckId) return
          // Ignore outgoing deck's pauseAtEndOfMediaItems pause while a crossfade ramp is finishing.
          if (!isPlaying && crossfadeController.isCrossfading) return
          if (player.playbackState == Player.STATE_ENDED) return
          gatewayListener?.onPlaybackStatusChanged(isPlaying = isPlaying, isEnded = false)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
          if (deckId != activeDeckId) return
          if (playbackState == Player.STATE_ENDED) {
            if (crossfadeController.isCrossfading) return
            gatewayListener?.onPlaybackStatusChanged(isPlaying = false, isEnded = true)
          } else if (playbackState == Player.STATE_READY) {
            emitFormatTelemetry(player.audioFormat, player.duration)
          }
        }

        override fun onMediaItemTransition(
          mediaItem: MediaItem?,
          reason: Int,
        ) {
          if (deckId != activeDeckId) return
          chainForDeck(deckId).clearReplayGainMetadata()
          val newIndex = player.currentMediaItemIndex
          val track = currentTracks.getOrNull(newIndex)
          if (track != null) {
            refreshSystemMediaMetadata(track)
          }
          gatewayListener?.onGaplessTrackChanged(newIndex, mediaItem?.mediaId)
        }

        override fun onTracksChanged(tracks: Tracks) {
          val isStandbyCrossfade = isIncomingStandbyCrossfading(deckId)
          if (deckId != activeDeckId && !isStandbyCrossfade) return
          for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_AUDIO && group.isSelected) {
              for (i in 0 until group.length) {
                if (group.isTrackSelected(i)) {
                  val format = group.getTrackFormat(i)
                  if (isStandbyCrossfade) {
                    handleStandbyReplayGain(deckId, format.metadata)
                  } else {
                    emitFormatTelemetry(format, player.duration)
                    emitReplayGainFromMetadata(format.metadata, player.currentMediaItem?.mediaId)
                  }
                  return
                }
              }
            }
          }
        }

        override fun onMetadata(metadata: Metadata) {
          if (isIncomingStandbyCrossfading(deckId)) {
            handleStandbyReplayGain(deckId, metadata)
            return
          }
          if (deckId != activeDeckId) return
          emitReplayGainFromMetadata(metadata, player.currentMediaItem?.mediaId)
        }

        override fun onPlayerError(error: PlaybackException) {
          if (deckId != activeDeckId) return
          val currentIdx = player.currentMediaItemIndex
          val track = currentTracks.getOrNull(currentIdx)
          gatewayListener?.onTrackPlaybackError(
            trackIndex = currentIdx,
            track = track,
            reason = error.errorCodeName,
          )
        }
      },
    )

    player.addAnalyticsListener(
      object : AnalyticsListener {
        override fun onAudioInputFormatChanged(
          eventTime: AnalyticsListener.EventTime,
          format: Format,
          decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
          if (isIncomingStandbyCrossfading(deckId)) {
            handleStandbyReplayGain(deckId, format.metadata)
            return
          }
          if (deckId != activeDeckId) return
          emitFormatTelemetry(format, player.duration)
          emitReplayGainFromMetadata(format.metadata, player.currentMediaItem?.mediaId)
        }
      },
    )
  }

  private fun emitFormatTelemetry(
    format: Format?,
    durationMs: Long,
  ) {
    val bitrateKbps =
      format?.let { f ->
        val raw = if (f.bitrate > 0) f.bitrate else f.averageBitrate
        if (raw > 0) (raw + 500) / 1000 else null
      }
    val sampleRateHz = format?.sampleRate?.takeIf { it > 0 }
    val channelCount = format?.channelCount?.takeIf { it > 0 }
    val channelMode =
      channelCount?.let { count ->
        if (count == 1) ChannelMode.MONO else ChannelMode.STEREO
      }
    val bitDepth =
      format?.pcmEncoding?.let { enc ->
        when (enc) {
          C.ENCODING_PCM_8BIT -> 8
          C.ENCODING_PCM_16BIT -> 16
          C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
          C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
          else -> null
        }
      }
    val codecLabel =
      AudioMetadataExtractor.normalizeCodecLabel(
        format?.sampleMimeType ?: format?.containerMimeType,
      ).takeIf { it.isNotEmpty() }

    if (sampleRateHz != null || bitDepth != null || channelCount != null) {
      sampleRateHz?.let { currentSampleRateHz = it }
      bitDepth?.let { currentBitDepth = it }
      channelCount?.let { currentChannelCount = it }
      refreshUsbDacRoute()
    }

    val validDuration = durationMs.takeIf { it != C.TIME_UNSET && it > 0L }
    if (bitrateKbps != null || sampleRateHz != null || channelMode != null || validDuration != null) {
      gatewayListener?.onAudioFormatUpdated(
        bitrateKbps = bitrateKbps,
        sampleRateHz = sampleRateHz,
        channelMode = channelMode,
        durationMs = validDuration,
      )
    }
    if (bitDepth != null || codecLabel != null) {
      gatewayListener?.onExtendedFormatUpdated(bitDepth = bitDepth, codecLabel = codecLabel)
    }
  }

  private fun effectiveCrossfadeDspSettings(): DspSettings =
    if (currentBitPerfectActive) currentDspSettings.copy(crossfadeSeconds = 0) else currentDspSettings

  private fun refreshUsbDacRoute() {
    if (!::usbDacRouter.isInitialized) return
    val status =
      usbDacRouter.updateRoute(
        mode = currentDspSettings.usbDacOutputMode,
        sampleRateHz = currentSampleRateHz,
        bitDepth = currentBitDepth,
        channelCount = currentChannelCount,
      )
    val nextBitPerfect = status.isBitPerfectActive
    if (nextBitPerfect != currentBitPerfectActive) {
      currentBitPerfectActive = nextBitPerfect
      chain0.setBitPerfectBypass(nextBitPerfect)
      chain1.setBitPerfectBypass(nextBitPerfect)
      crossfadeController.updateSettings(effectiveCrossfadeDspSettings())
      if (!crossfadeController.isCrossfading) {
        clearCrossfadeTrackingState()
      }
      rebuildAudioDecksPreservingPlayback()
    }
    gatewayListener?.onUsbDacRouteStatusChanged(status)
  }

  private fun isIncomingStandbyCrossfading(deckId: Int): Boolean =
    deckId != activeDeckId &&
      crossfadeController.isCrossfading &&
      deckId == crossfadeController.standbyDeck.deckId

  private fun handleStandbyReplayGain(
    deckId: Int,
    metadata: Metadata?,
  ) {
    if (metadata == null) return
    val parsed = ReplayGainTagParser.parseMetadata(metadata)
    if (parsed != ReplayGainMetadata.EMPTY) {
      standbyParsedReplayGain = standbyParsedReplayGain.mergedWith(parsed)
      chainForDeck(deckId).setReplayGainMetadata(standbyParsedReplayGain)
    }
  }

  private fun cancelActiveCrossfade() {
    crossfadeController.cancelCrossfade()
    clearCrossfadeTrackingState()
  }

  private fun clearCrossfadeTrackingState() {
    standbyNeedsQueueResync = false
    incomingCrossfadeTargetIndex = -1
    incomingCrossfadeTargetTrack = null
    standbyParsedReplayGain = ReplayGainMetadata.EMPTY
  }

  private fun splicePlayerQueueAroundCurrent(
    player: ExoPlayer,
    tracks: List<AudioTrack>,
    mediaItems: List<MediaItem>,
    targetIndex: Int,
  ) {
    val safeIdx = targetIndex.coerceIn(0, mediaItems.lastIndex)
    val oldIdx = player.currentMediaItemIndex
    val count = player.mediaItemCount
    if (oldIdx in 0 until count && player.getMediaItemAt(oldIdx).mediaId == tracks[safeIdx].id) {
      if (oldIdx + 1 < count) {
        player.removeMediaItems(oldIdx + 1, count)
      }
      if (oldIdx > 0) {
        player.removeMediaItems(0, oldIdx)
      }
      if (safeIdx > 0) {
        player.addMediaItems(0, mediaItems.subList(0, safeIdx))
      }
      if (safeIdx + 1 < mediaItems.size) {
        player.addMediaItems(mediaItems.subList(safeIdx + 1, mediaItems.size))
      }
    } else {
      player.setMediaItems(mediaItems, safeIdx, 0L)
      player.prepare()
    }
  }

  private fun emitReplayGainFromMetadata(
    metadata: Metadata?,
    trackId: String?,
  ) {
    if (metadata == null) return
    val parsed = ReplayGainTagParser.parseMetadata(metadata)
    if (parsed != ReplayGainMetadata.EMPTY) {
      gatewayListener?.onReplayGainMetadataParsed(trackId, parsed)
    }
  }

  private fun refreshSystemMediaMetadata(track: AudioTrack) {
    val baseMetadata = artworkExtractor.buildSystemMediaMetadata(track, artworkBytes = null)
    forwardingPlayer.updateSystemMetadata(baseMetadata)

    artworkJob?.cancel()
    artworkJob =
      serviceScope.launch {
        val artworkBytes = artworkExtractor.extractArtwork(track.uriString)
        val currentIdx = activePlayer().currentMediaItemIndex
        val currentActiveTrack = currentTracks.getOrNull(currentIdx)
        if (currentActiveTrack?.id == track.id) {
          val enriched = artworkExtractor.buildSystemMediaMetadata(track, artworkBytes)
          forwardingPlayer.updateSystemMetadata(enriched)
        }
      }
  }

  private fun activePlayer(): ExoPlayer = if (activeDeckId == 0) player0 else player1

  private fun playerForDeck(deckId: Int): ExoPlayer = if (deckId == 0) player0 else player1

  private fun activeChain(): DroidAmpDspChain = if (activeDeckId == 0) chain0 else chain1

  private fun chainForDeck(deckId: Int): DroidAmpDspChain = if (deckId == 0) chain0 else chain1

  private fun buildMediaItem(track: AudioTrack): MediaItem {
    val metadata = artworkExtractor.buildSystemMediaMetadata(track, artworkBytes = null)
    return MediaItem.Builder()
      .setMediaId(track.id)
      .setUri(Uri.parse(track.uriString))
      .setMediaMetadata(metadata)
      .build()
  }

  private fun toMedia3RepeatMode(mode: RepeatMode): Int =
    when (mode) {
      RepeatMode.OFF -> Player.REPEAT_MODE_OFF
      RepeatMode.ALL -> Player.REPEAT_MODE_ALL
      RepeatMode.ONE -> Player.REPEAT_MODE_ONE
    }

  private inner class ExoCrossfadeDeck(
    override val deckId: Int,
  ) : CrossfadeDeck {
    private val player: ExoPlayer
      get() = playerForDeck(deckId)

    override fun setPlayerVolume(volume0To1: Float) {
      player.volume = volume0To1.coerceIn(0f, 1f)
    }

    override fun setPauseAtEndOfMediaItems(pause: Boolean) {
      player.pauseAtEndOfMediaItems = pause
    }

    override fun prepareTrack(
      track: AudioTrack,
      startPositionMs: Long,
      playWhenReady: Boolean,
      targetIndex: Int,
    ) {
      val candidateIndex =
        if (targetIndex in currentTracks.indices && currentTracks[targetIndex].id == track.id) {
          targetIndex
        } else {
          currentTracks.indexOfFirst { it.id == track.id }
        }
      if (candidateIndex in currentMediaItems.indices) {
        player.setMediaItems(currentMediaItems, candidateIndex, startPositionMs)
      } else {
        player.setMediaItem(buildMediaItem(track), startPositionMs)
      }
      player.prepare()
      player.playWhenReady = playWhenReady
    }

    override fun play() {
      player.play()
    }

    override fun pause() {
      player.pause()
    }

    override fun stopAndClear() {
      player.stop()
      player.clearMediaItems()
    }
  }

  private fun checkpointSessionPositionAsync() {
    if (!::playbackSessionStore.isInitialized || currentTracks.isEmpty()) return
    val player = activePlayer()
    val idx = player.currentMediaItemIndex
    val track = currentTracks.getOrNull(idx) ?: return
    val posMs = player.currentPosition.coerceAtLeast(0L)
    val nowMs = System.currentTimeMillis()
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
      playbackSessionStore.updatePositionAndIndexIfMatching(
        trackId = track.id,
        currentIndex = idx,
        positionMs = posMs,
        savedAtEpochMs = nowMs,
      )
    }
  }

  private fun handlePlaybackResumption(): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
    val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
    serviceScope.launch {
      try {
        persistedHydrationDeferred.await()
        val saved = playbackSessionStore.load()?.sanitized()
        if (saved == null || saved.queue.isEmpty()) {
          future.setException(IllegalStateException("No saved playback queue"))
          return@launch
        }
        currentTracks = saved.queue
        resumedUnshuffledTracks =
          if (saved.unshuffledQueue.isNotEmpty()) saved.unshuffledQueue else saved.queue
        currentMediaItems = saved.queue.map(::buildMediaItem)
        val safeIdx = saved.currentIndex.coerceIn(0, saved.queue.lastIndex)
        val safePos = saved.positionMs.coerceAtLeast(0L)
        activePlayer().repeatMode = toMedia3RepeatMode(currentRepeatMode)
        activePlayer().shuffleModeEnabled = false
        refreshSystemMediaMetadata(saved.queue[safeIdx])
        future.set(MediaSession.MediaItemsWithStartPosition(currentMediaItems, safeIdx, safePos))
      } catch (t: Throwable) {
        future.setException(t)
        if (t is CancellationException) throw t
      }
    }
    return future
  }

  private inner class DroidAmpMediaSessionCallback : MediaSession.Callback {
    override fun onConnect(
      session: MediaSession,
      controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult = super.onConnect(session, controller)

    override fun onPlaybackResumption(
      mediaSession: MediaSession,
      controller: MediaSession.ControllerInfo,
      isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = handlePlaybackResumption()
  }

  private inner class WinampForwardingPlayer(
    initialDelegate: ExoPlayer,
  ) : ForwardingPlayer(initialDelegate) {

    private val trackedListeners = CopyOnWriteArraySet<Player.Listener>()

    @Volatile
    private var overrideMetadata: MediaMetadata? = null

    fun swapDelegate(newDelegate: ExoPlayer) {
      val oldListeners = trackedListeners.toList()
      val prev = wrappedPlayer
      if (prev === newDelegate) return
      for (listener in oldListeners) {
        super.removeListener(listener)
      }
      val nextWrapper = WinampForwardingPlayer(newDelegate).also { wrapper ->
        wrapper.overrideMetadata = this.overrideMetadata
      }
      forwardingPlayer = nextWrapper
      mediaSession?.setPlayer(nextWrapper)
      for (listener in oldListeners) {
        if (!nextWrapper.hasTrackedListener(listener)) {
          nextWrapper.addListener(listener)
        }
      }
    }

    fun updateSystemMetadata(metadata: MediaMetadata) {
      overrideMetadata = metadata
      for (listener in trackedListeners) {
        listener.onMediaMetadataChanged(metadata)
      }
    }

    override fun addListener(listener: Player.Listener) {
      trackedListeners.add(listener)
      super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
      trackedListeners.remove(listener)
      super.removeListener(listener)
    }

    fun hasTrackedListener(listener: Player.Listener): Boolean = listener in trackedListeners

    override fun getMediaMetadata(): MediaMetadata = overrideMetadata ?: super.getMediaMetadata()

    override fun isCommandAvailable(command: @Player.Command Int): Boolean =
      when (command) {
        Player.COMMAND_PLAY_PAUSE,
        Player.COMMAND_STOP,
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_NEXT,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS,
        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        -> true
        else -> super.isCommandAvailable(command)
      }

    override fun getAvailableCommands(): Player.Commands =
      super.getAvailableCommands()
        .buildUpon()
        .addAll(
          Player.COMMAND_PLAY_PAUSE,
          Player.COMMAND_STOP,
          Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
          Player.COMMAND_SEEK_TO_NEXT,
          Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
          Player.COMMAND_SEEK_TO_PREVIOUS,
          Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        )
        .build()

    override fun play() {
      val listener = gatewayListener
      if (listener != null) {
        listener.onRemoteTransportAction(RemoteTransportAction.PLAY)
      } else {
        if (playbackState == Player.STATE_IDLE && mediaItemCount > 0) {
          prepare()
        }
        super.play()
      }
    }

    override fun pause() {
      val listener = gatewayListener
      if (listener != null) {
        listener.onRemoteTransportAction(RemoteTransportAction.PAUSE)
      } else {
        super.pause()
      }
    }

    override fun stop() {
      val listener = gatewayListener
      if (listener != null) {
        listener.onRemoteTransportAction(RemoteTransportAction.STOP)
      } else {
        cancelActiveCrossfade()
        super.pause()
        super.seekTo(0L)
        super.stop()
      }
    }

    override fun seekTo(positionMs: Long) {
      val listener = gatewayListener
      if (listener != null) {
        listener.onRemoteSeekTo(positionMs)
      } else {
        super.seekTo(positionMs)
      }
    }

    override fun seekTo(
      mediaItemIndex: Int,
      positionMs: Long,
    ) {
      val listener = gatewayListener
      if (listener != null && mediaItemIndex == currentMediaItemIndex) {
        listener.onRemoteSeekTo(positionMs)
      } else {
        cancelActiveCrossfade()
        super.seekTo(mediaItemIndex, positionMs)
        val track = this@DroidAmpPlaybackService.currentTracks.getOrNull(mediaItemIndex)
        if (track != null) {
          refreshSystemMediaMetadata(track)
        }
        listener?.onGaplessTrackChanged(mediaItemIndex, track?.id)
        if (listener != null && positionMs > 0L) {
          listener.onRemoteSeekTo(positionMs)
        }
      }
    }

    override fun seekToNext() {
      handleRemoteNext()
    }

    override fun seekToNextMediaItem() {
      handleRemoteNext()
    }

    override fun seekToPrevious() {
      handleRemotePrevious()
    }

    override fun seekToPreviousMediaItem() {
      handleRemotePrevious()
    }

    private fun handleRemoteNext() {
      val listener = gatewayListener
      if (listener != null) {
        listener.onRemoteTransportAction(RemoteTransportAction.NEXT)
      } else if (mediaItemCount > 0) {
        cancelActiveCrossfade()
        val nextIdx = (currentMediaItemIndex + 1) % mediaItemCount
        super.seekTo(nextIdx, 0L)
      }
    }

    private fun handleRemotePrevious() {
      val listener = gatewayListener
      if (listener != null) {
        listener.onRemoteTransportAction(RemoteTransportAction.PREVIOUS)
      } else if (mediaItemCount > 0) {
        cancelActiveCrossfade()
        if (currentPosition > Media3AudioEngineController.PREVIOUS_RESTART_THRESHOLD_MS) {
          super.seekTo(0L)
        } else {
          val prevIdx = if (currentMediaItemIndex <= 0) mediaItemCount - 1 else currentMediaItemIndex - 1
          super.seekTo(prevIdx, 0L)
        }
      }
    }
  }

  private inner class ServiceGatewayImpl : AudioEngineGateway {
    override val managesPlaylistTransitions: Boolean
      get() = true

    override fun setListener(listener: AudioEngineGateway.Listener?) {
      gatewayListener = listener
    }

    override fun setQueue(
      tracks: List<AudioTrack>,
      startIndex: Int,
      playWhenReady: Boolean,
    ) {
      cancelActiveCrossfade()
      currentTracks = tracks
      resumedUnshuffledTracks = emptyList()
      currentMediaItems = tracks.map(::buildMediaItem)
      val player = activePlayer()

      if (currentMediaItems.isEmpty()) {
        player.stop()
        player.clearMediaItems()
        return
      }

      val safeIdx = startIndex.coerceIn(0, currentMediaItems.lastIndex)
      player.repeatMode = toMedia3RepeatMode(currentRepeatMode)
      player.shuffleModeEnabled = false
      player.setMediaItems(currentMediaItems, safeIdx, 0L)
      player.prepare()
      player.playWhenReady = playWhenReady
      refreshSystemMediaMetadata(tracks[safeIdx])
    }

    override fun restoreQueueAtPosition(
      tracks: List<AudioTrack>,
      startIndex: Int,
      positionMs: Long,
    ) {
      cancelActiveCrossfade()
      currentTracks = tracks
      resumedUnshuffledTracks = emptyList()
      currentMediaItems = tracks.map(::buildMediaItem)
      val player = activePlayer()

      if (currentMediaItems.isEmpty()) {
        player.stop()
        player.clearMediaItems()
        return
      }

      val safeIdx = startIndex.coerceIn(0, currentMediaItems.lastIndex)
      val safePos = positionMs.coerceAtLeast(0L)
      player.repeatMode = toMedia3RepeatMode(currentRepeatMode)
      player.shuffleModeEnabled = false
      player.setMediaItems(currentMediaItems, safeIdx, safePos)
      player.prepare()
      player.playWhenReady = false
      refreshSystemMediaMetadata(tracks[safeIdx])
    }

    override fun syncQueueWithoutInterrupting(
      tracks: List<AudioTrack>,
      currentIndex: Int,
    ) {
      currentTracks = tracks
      resumedUnshuffledTracks = emptyList()
      currentMediaItems = tracks.map(::buildMediaItem)
      val player = activePlayer()

      if (currentMediaItems.isEmpty()) {
        cancelActiveCrossfade()
        player.stop()
        player.clearMediaItems()
        return
      }

      if (crossfadeController.isCrossfading) {
        val targetTrack = incomingCrossfadeTargetTrack
        val updatedIncomingIdx =
          when {
            targetTrack != null &&
              incomingCrossfadeTargetIndex in tracks.indices &&
              tracks[incomingCrossfadeTargetIndex].id == targetTrack.id -> incomingCrossfadeTargetIndex
            targetTrack != null -> tracks.indexOfFirst { it.id == targetTrack.id }
            else -> -1
          }
        if (updatedIncomingIdx in tracks.indices) {
          incomingCrossfadeTargetIndex = updatedIncomingIdx
          standbyNeedsQueueResync = true
        } else {
          cancelActiveCrossfade()
        }
      }

      val safeIdx = currentIndex.coerceIn(0, currentMediaItems.lastIndex)
      splicePlayerQueueAroundCurrent(
        player = player,
        tracks = tracks,
        mediaItems = currentMediaItems,
        targetIndex = safeIdx,
      )
    }

    override fun selectTrackAt(
      index: Int,
      playWhenReady: Boolean,
    ) {
      cancelActiveCrossfade()
      if (index !in currentTracks.indices) return
      val player = activePlayer()
      if (player.mediaItemCount != currentMediaItems.size) {
        player.setMediaItems(currentMediaItems, index, 0L)
        player.prepare()
      } else {
        player.seekTo(index, 0L)
      }
      player.playWhenReady = playWhenReady
      if (playWhenReady && player.playbackState == Player.STATE_IDLE) {
        player.prepare()
      }
      refreshSystemMediaMetadata(currentTracks[index])
    }

    override fun play() {
      val player = activePlayer()
      if (player.mediaItemCount == 0 && currentMediaItems.isNotEmpty()) {
        player.setMediaItems(currentMediaItems, 0, 0L)
      }
      if (player.playbackState == Player.STATE_IDLE) {
        player.prepare()
      }
      player.play()
    }

    override fun pause() {
      cancelActiveCrossfade()
      activePlayer().pause()
      checkpointSessionPositionAsync()
    }

    override fun stop() {
      cancelActiveCrossfade()
      val player = activePlayer()
      player.pause()
      if (player.mediaItemCount > 0) {
        player.seekTo(player.currentMediaItemIndex.coerceIn(0, player.mediaItemCount - 1), 0L)
      }
      player.stop()
      checkpointSessionPositionAsync()
    }

    override fun seekTo(positionMs: Long) {
      cancelActiveCrossfade()
      activePlayer().seekTo(positionMs.coerceAtLeast(0L))
    }

    override fun setRepeatMode(mode: RepeatMode) {
      hasClientRepeatMode = true
      currentRepeatMode = mode
      val m3Mode = toMedia3RepeatMode(mode)
      player0.repeatMode = m3Mode
      player1.repeatMode = m3Mode
    }

    override fun setShuffleEnabled(enabled: Boolean) {
      hasClientShuffle = true
      currentShuffle = enabled
      player0.shuffleModeEnabled = false
      player1.shuffleModeEnabled = false
    }

    override fun applyDspSettings(settings: DspSettings) {
      hasClientDspSettings = true
      currentDspSettings = settings.sanitized()
      chain0.applyDspSettings(currentDspSettings)
      chain1.applyDspSettings(currentDspSettings)
      refreshUsbDacRoute()
      crossfadeController.updateSettings(effectiveCrossfadeDspSettings())
      if (!crossfadeController.isCrossfading) {
        clearCrossfadeTrackingState()
      }
    }

    override fun applyEqualizerState(state: EqualizerState) {
      hasClientEqState = true
      currentEqualizerState = state
      chain0.applyEqualizerState(state)
      chain1.applyEqualizerState(state)
    }

    override fun applyParametricEqState(state: ParametricEqState) {
      hasClientPeqState = true
      currentParametricEqState = state
      chain0.applyParametricEqState(state)
      chain1.applyParametricEqState(state)
    }

    override fun applyOutputDeviceIsHeadphoneOrUsbDac(isHeadphoneOrUsbDac: Boolean) {
      currentIsHeadphoneOrUsbDac = isHeadphoneOrUsbDac
      chain0.setOutputDeviceIsHeadphoneOrUsbDac(isHeadphoneOrUsbDac)
      chain1.setOutputDeviceIsHeadphoneOrUsbDac(isHeadphoneOrUsbDac)
      refreshUsbDacRoute()
    }

    override fun applyVolume(volume0To255: Int) {
      hasClientVolume = true
      currentVolume = volume0To255.coerceIn(PlaybackState.MIN_VOLUME, PlaybackState.MAX_VOLUME)
      chain0.setVolume(currentVolume)
      chain1.setVolume(currentVolume)
    }

    override fun applyBalance(balanceMinus127To127: Int) {
      hasClientBalance = true
      currentBalance = balanceMinus127To127.coerceIn(PlaybackState.MIN_BALANCE, PlaybackState.MAX_BALANCE)
      chain0.setBalance(currentBalance)
      chain1.setBalance(currentBalance)
    }

    override fun applyReplayGainMetadata(metadata: ReplayGainMetadata) {
      currentReplayGain = metadata
      activeChain().setReplayGainMetadata(metadata)
    }

    override fun readVisualizerFrame(isPlaying: Boolean): VisualizerFrame =
      activeChain().readVisualizerFrame(isPlaying)

    override fun applyVisualizerConfig(
      mode: VisualizerMode,
      capturePcm: Boolean,
    ) {
      currentVisualizerMode = mode
      currentCapturePcmForVisualizer = capturePcm
      chain0.setVisualizerConfig(mode, capturePcm)
      chain1.setVisualizerConfig(mode, capturePcm)
    }

    override fun resetVisualizer() {
      chain0.resetVisualizer()
      chain1.resetVisualizer()
    }

    override fun clearClipIndicator() {
      chain0.clearClipIndicator()
      chain1.clearClipIndicator()
    }

    override fun currentPositionMs(): Long = activePlayer().currentPosition.coerceAtLeast(0L)

    override fun currentDurationMs(): Long {
      val raw = activePlayer().duration
      return if (raw == C.TIME_UNSET || raw < 0L) 0L else raw
    }

    override fun onCrossfadeProgressTick(
      isPlaying: Boolean,
      positionMs: Long,
      durationMs: Long,
      currentTrack: AudioTrack?,
      nextCandidate: CrossfadeController.NextTrackCandidate?,
    ) {
      crossfadeController.onProgress(
        isPlaying = isPlaying,
        positionMs = positionMs,
        durationMs = durationMs,
        currentTrack = currentTrack,
        nextCandidate = nextCandidate,
      )
    }

    override fun cancelCrossfade() {
      cancelActiveCrossfade()
    }

    override fun setHandleAudioBecomingNoisy(enabled: Boolean) {
      runOnMainThread {
        hasClientHandleNoisy = true
        currentHandleAudioBecomingNoisy = enabled
        player0.setHandleAudioBecomingNoisy(enabled)
        player1.setHandleAudioBecomingNoisy(enabled)
      }
    }

    override fun setLowLatencyAudioBuffer(enabled: Boolean) {
      runOnMainThread {
        hasClientLowLatency = true
        if (currentLowLatencyAudioBuffer == enabled) return@runOnMainThread
        currentLowLatencyAudioBuffer = enabled
        rebuildAudioDecksPreservingPlayback()
      }
    }

    override fun refreshMediaNotification() {
      runOnMainThread {
        val session = mediaSession ?: return@runOnMainThread
        val player = activePlayer()
        if (player.mediaItemCount > 0 && (player.isPlaying || player.playWhenReady)) {
          this@DroidAmpPlaybackService.onUpdateNotification(session, true)
        }
      }
    }
  }

  companion object {
    const val ACTION_LOCAL_BIND = "com.droidamp.player.audio.service.LOCAL_BIND"
    private const val MEDIA_SESSION_ID = "droidamp_media_session"
    private const val NOTIFICATION_CHANNEL_ID = "droidamp_playback_channel"
    private const val NOTIFICATION_ID = 1001
  }
}
