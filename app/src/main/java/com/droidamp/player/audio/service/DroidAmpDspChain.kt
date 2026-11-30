package com.droidamp.player.audio.service

import androidx.annotation.OptIn
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags
import com.droidamp.player.audio.audiophile.Bs2bCrossfeedProcessor
import com.droidamp.player.audio.audiophile.FloatPipelineNormalizerProcessor
import com.droidamp.player.audio.audiophile.OutputDitherProcessor
import com.droidamp.player.audio.audiophile.ParametricEqProcessor
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.SoftKneeLimiterProcessor
import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.audio.dsp.ReplayGainProcessor
import com.droidamp.player.audio.dsp.VisualizerTapProcessor
import com.droidamp.player.audio.dsp.VolumeBalanceProcessor
import com.droidamp.player.audio.dsp.WinampTenBandEqProcessor
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.domain.model.VisualizerMode

/**
 * Per-player inline PCM DSP chain in audiophile Winamp processing order:
 * FloatNormalizer -> ReplayGain -> 10-Band EQ -> Volume/Balance -> Soft-Knee Limiter ->
 * Visualizer/True-Peak Tap -> Output Dither/Clamp.
 *
 * Each ExoPlayer deck MUST own a dedicated instance so each VisualizerTapProcessor's
 * SPSC LockFreeAudioRingBuffer has strictly one audio render producer thread.
 */
@OptIn(UnstableApi::class)
class DroidAmpDspChain(
  val floatNormalizerProcessor: FloatPipelineNormalizerProcessor = FloatPipelineNormalizerProcessor(),
  val replayGainProcessor: ReplayGainProcessor = ReplayGainProcessor(),
  val parametricEqProcessor: ParametricEqProcessor = ParametricEqProcessor(),
  val eqProcessor: WinampTenBandEqProcessor = WinampTenBandEqProcessor(),
  val bs2bCrossfeedProcessor: Bs2bCrossfeedProcessor = Bs2bCrossfeedProcessor(),
  val volumeBalanceProcessor: VolumeBalanceProcessor = VolumeBalanceProcessor(),
  val softKneeLimiterProcessor: SoftKneeLimiterProcessor = SoftKneeLimiterProcessor(),
  val visualizerTapProcessor: VisualizerTapProcessor = VisualizerTapProcessor(),
  val outputDitherProcessor: OutputDitherProcessor = OutputDitherProcessor(),
) {
  @Suppress("unused")
  constructor(
    replayGainProcessor: ReplayGainProcessor,
    eqProcessor: WinampTenBandEqProcessor,
    volumeBalanceProcessor: VolumeBalanceProcessor,
    visualizerTapProcessor: VisualizerTapProcessor,
  ) : this(
    floatNormalizerProcessor = FloatPipelineNormalizerProcessor(),
    replayGainProcessor = replayGainProcessor,
    parametricEqProcessor = ParametricEqProcessor(),
    eqProcessor = eqProcessor,
    bs2bCrossfeedProcessor = Bs2bCrossfeedProcessor(),
    volumeBalanceProcessor = volumeBalanceProcessor,
    softKneeLimiterProcessor = SoftKneeLimiterProcessor(),
    visualizerTapProcessor = visualizerTapProcessor,
    outputDitherProcessor = OutputDitherProcessor(),
  )

  @Volatile private var latestSettings: DspSettings = DspSettings()
  @Volatile private var latestEqState: EqualizerState = EqualizerState()
  @Volatile private var latestPeqState: ParametricEqState = ParametricEqState()
  @Volatile private var isHeadphoneOrUsbDacActive: Boolean = false
  @Volatile private var bitPerfectActive: Boolean = false

  init {
    visualizerTapProcessor.limiterGainReductionProvider = {
      softKneeLimiterProcessor.currentGainReductionDb
    }
  }

  fun asArray(): Array<AudioProcessor> =
    buildList {
      if (AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE) add(floatNormalizerProcessor)
      add(replayGainProcessor)
      if (AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ) add(parametricEqProcessor)
      add(eqProcessor)
      if (AudiophileFeatureFlags.ENABLE_BS2B_CROSSFEED) add(bs2bCrossfeedProcessor)
      add(volumeBalanceProcessor)
      if (AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER) add(softKneeLimiterProcessor)
      add(visualizerTapProcessor)
      if (AudiophileFeatureFlags.ENABLE_OUTPUT_DITHER || AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE) {
        add(outputDitherProcessor)
      }
    }.toTypedArray()

  fun setBitPerfectBypass(bypass: Boolean) {
    bitPerfectActive = bypass
    floatNormalizerProcessor.bitPerfectBypass = bypass
    replayGainProcessor.setBypassState(bitPerfectBypass = bypass)
    parametricEqProcessor.bitPerfectBypass = bypass
    eqProcessor.bitPerfectBypass = bypass
    bs2bCrossfeedProcessor.setBypassState(bitPerfectBypass = bypass)
    volumeBalanceProcessor.bitPerfectBypass = bypass
    softKneeLimiterProcessor.bitPerfectBypass = bypass
    visualizerTapProcessor.bitPerfectBypass = bypass
    outputDitherProcessor.bitPerfectBypass = bypass
    updateAbBypassAndCompensation()
  }

  fun setOutputDeviceIsHeadphoneOrUsbDac(isHeadphoneOrUsbDac: Boolean) {
    isHeadphoneOrUsbDacActive = isHeadphoneOrUsbDac
    updateBs2bRoutingBypass()
  }

  fun applyDspSettings(settings: DspSettings) {
    val safe = settings.sanitized()
    latestSettings = safe
    replayGainProcessor.setConfig(
      mode = safe.replayGainMode,
      preampDb = safe.replayGainPreampDb,
      untaggedPreampDb = safe.replayGainUntaggedPreampDb,
      preventClipping = safe.replayGainPreventClipping,
    )
    bs2bCrossfeedProcessor.setConfig(
      preset = safe.bs2bPreset,
      customCutoffHz = safe.bs2bCustomCutoffHz,
      customFeedDb = safe.bs2bCustomFeedDb,
    )
    updateBs2bRoutingBypass()
    softKneeLimiterProcessor.enabled = safe.limiterEnabled
    outputDitherProcessor.mode = safe.outputDitherMode
    updateAbBypassAndCompensation()
  }

  private fun updateBs2bRoutingBypass() {
    bs2bCrossfeedProcessor.setRoutingBypass(
      latestSettings.bs2bHeadphonesOnly && !isHeadphoneOrUsbDacActive,
    )
  }

  private fun updateAbBypassAndCompensation() {
    val abBypass = latestSettings.abTrueBypassEnabled && !bitPerfectActive
    eqProcessor.abTrueBypass = abBypass
    parametricEqProcessor.abTrueBypass = abBypass
    bs2bCrossfeedProcessor.setBypassState(abTrueBypass = abBypass)
    softKneeLimiterProcessor.abTrueBypass = abBypass
    replayGainProcessor.setBypassState(
      abTrueBypass = abBypass,
      abBypassLoudnessMatched = latestSettings.abBypassLoudnessMatched,
    )
    val compDb =
      if (abBypass && latestSettings.abBypassLoudnessMatched) {
        val eqPre = if (latestEqState.enabled) latestEqState.preampDb else 0f
        val peqPre =
          if (latestPeqState.enabled && AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ) {
            latestPeqState.preampDb
          } else {
            0f
          }
        (eqPre + peqPre).coerceIn(-24f, 12f)
      } else {
        0f
      }
    volumeBalanceProcessor.setAbCompensationDb(compDb)
  }

  fun applyParametricEqState(state: ParametricEqState) {
    latestPeqState = state
    parametricEqProcessor.updateState(state)
    updateAbBypassAndCompensation()
  }

  fun applyEqualizerState(state: EqualizerState) {
    latestEqState = state
    eqProcessor.updateEqualizerState(state)
    updateAbBypassAndCompensation()
  }

  fun setVolume(volume0To255: Int) {
    volumeBalanceProcessor.setVolume(volume0To255)
  }

  fun setBalance(balanceMinus127To127: Int) {
    volumeBalanceProcessor.setBalance(balanceMinus127To127)
  }

  fun setReplayGainMetadata(metadata: ReplayGainMetadata) {
    replayGainProcessor.setTrackMetadata(metadata)
  }

  fun clearReplayGainMetadata() {
    replayGainProcessor.clearTrackMetadata()
  }

  fun clearClipIndicator() {
    visualizerTapProcessor.clearClipIndicator()
  }

  fun readVisualizerFrame(isPlaying: Boolean): VisualizerFrame =
    visualizerTapProcessor.readVisualizerFrame(isPlaying)

  fun setVisualizerConfig(
    mode: VisualizerMode,
    capturePcm: Boolean,
  ) {
    visualizerTapProcessor.setVisualizerConfig(mode, capturePcm)
  }

  fun resetVisualizer() {
    visualizerTapProcessor.resetVisualizer()
  }
}
