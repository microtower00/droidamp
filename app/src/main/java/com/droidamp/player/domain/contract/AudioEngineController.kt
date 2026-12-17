package com.droidamp.player.domain.contract

import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.UsbDacRouteStatus
import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.audio.service.AudioOutputDeviceInfo
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqPreset
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.domain.model.PlaylistSortOrder
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.storage.StartupVolumeMode
import com.droidamp.player.storage.VolumeKeyMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface PlaybackRecoveryNotice {
  data class MissingTrackSkipped(
    val track: AudioTrack,
    val reason: String,
    val autoSkippedToNext: Boolean,
  ) : PlaybackRecoveryNotice
}

private val DefaultDspSettingsFlow: StateFlow<DspSettings> =
  MutableStateFlow(DspSettings()).asStateFlow()
private val DefaultPlaybackRecoveryNoticeFlow: StateFlow<PlaybackRecoveryNotice?> =
  MutableStateFlow<PlaybackRecoveryNotice?>(null).asStateFlow()
private val DefaultOutputDeviceFlow: StateFlow<AudioOutputDeviceInfo> =
  MutableStateFlow(AudioOutputDeviceInfo.PHONE_SPEAKER).asStateFlow()
private val DefaultUsbDacRouteStatusFlow: StateFlow<UsbDacRouteStatus> =
  MutableStateFlow(UsbDacRouteStatus()).asStateFlow()

interface AudioEngineController {
  val playbackState: StateFlow<PlaybackState>
  val visualizerFrame: StateFlow<VisualizerFrame>
  val dspSettings: StateFlow<DspSettings>
    get() = DefaultDspSettingsFlow
  val playbackRecoveryNotice: StateFlow<PlaybackRecoveryNotice?>
    get() = DefaultPlaybackRecoveryNoticeFlow
  val activeOutputDevice: StateFlow<AudioOutputDeviceInfo>
    get() = DefaultOutputDeviceFlow
  val usbDacRouteStatus: StateFlow<UsbDacRouteStatus>
    get() = DefaultUsbDacRouteStatusFlow

  fun play()
  fun pause()
  fun stop()
  fun next()
  fun previous()
  fun seekTo(positionMs: Long)
  fun playTrackAt(index: Int)

  fun replaceQueue(tracks: List<AudioTrack>, startIndex: Int = 0, autoPlay: Boolean = true)
  fun currentUnshuffledQueue(): List<AudioTrack> = playbackState.value.queue
  fun restoreQueueSnapshot(
    tracks: List<AudioTrack>,
    unshuffledTracks: List<AudioTrack> = tracks,
    currentIndex: Int,
    positionMs: Long,
    targetStatus: PlaybackStatus,
  ) {
    val autoPlay = targetStatus == PlaybackStatus.PLAYING
    replaceQueue(tracks = tracks, startIndex = currentIndex, autoPlay = autoPlay)
    if (positionMs > 0L && targetStatus != PlaybackStatus.STOPPED) {
      seekTo(positionMs)
    }
  }
  fun enqueueTracks(tracks: List<AudioTrack>)
  fun removeIndices(indices: Set<Int>)
  fun cropIndices(indices: Set<Int>)
  fun clearQueue()
  fun moveTrack(fromIndex: Int, toIndex: Int)
  fun moveTracksBy(indices: Set<Int>, delta: Int) {}
  fun sortQueue(order: PlaylistSortOrder)
  fun reverseQueue()
  fun randomizeQueue()

  fun setVolume(volume0To255: Int)
  fun setBalance(balanceMinus127To127: Int)
  fun applyColdLaunchVolumeResetIfStopped(
    defaultVolume: Int = PlaybackState.DEFAULT_COLD_LAUNCH_VOLUME,
  )

  fun setEqEnabled(enabled: Boolean)
  fun setEqAutoEnabled(enabled: Boolean)
  fun setPreampDb(db: Float)
  fun setEqBandDb(bandIndex: Int, db: Float)
  fun setEqBands(bandsDb: List<Float>)
  fun applyEqPreset(preset: EqPreset)

  fun toggleShuffle()
  fun cycleRepeatMode()
  fun toggleTimeDisplayMode()
  fun cycleVisualizerMode()
  fun clearClipIndicator() {}
  fun setUiVisibility(isAppForeground: Boolean, isDeckVisible: Boolean) {}

  fun setDspSettings(settings: DspSettings) {}
  fun setParametricEqState(state: ParametricEqState) {}
  fun setFallbackReplayGain(uriString: String, metadata: ReplayGainMetadata) {}

  fun setReplayGainMetadata(
    trackId: String,
    trackGainDb: Float?,
    trackPeak: Float?,
    albumGainDb: Float?,
    albumPeak: Float?,
  ) {}

  fun setVolumeKeyMode(mode: VolumeKeyMode) {}
  fun setPauseOnDisconnect(enabled: Boolean) {}
  fun setAutoResumeOnReconnect(enabled: Boolean) {}
  fun setStartupVolumeMode(mode: StartupVolumeMode) {}
  fun setLowLatencyAudioBuffer(enabled: Boolean) {}
  fun removeTrackByUri(uriString: String) {}
  fun dismissPlaybackRecoveryNotice() {}
  fun refreshMediaNotification() {}
}
