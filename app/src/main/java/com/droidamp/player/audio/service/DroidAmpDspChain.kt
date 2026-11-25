package com.droidamp.player.audio.service

import androidx.annotation.OptIn
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags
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
  val volumeBalanceProcessor: VolumeBalanceProcessor = VolumeBalanceProcessor(),
  val softKneeLimiterProcessor: SoftKneeLimiterProcessor = SoftKneeLimiterProcessor(),
  val visualizerTapProcessor: VisualizerTapProcessor = VisualizerTapProcessor(),
  val outputDitherProcessor: OutputDitherProcessor = OutputDitherProcessor(),
) {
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
      add(volumeBalanceProcessor)
      if (AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER) add(softKneeLimiterProcessor)
      add(visualizerTapProcessor)
      if (AudiophileFeatureFlags.ENABLE_OUTPUT_DITHER || AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE) {
        add(outputDitherProcessor)
      }
    }.toTypedArray()

  fun setBitPerfectBypass(bypass: Boolean) {
    floatNormalizerProcessor.bitPerfectBypass = bypass
    replayGainProcessor.bitPerfectBypass = bypass
    parametricEqProcessor.bitPerfectBypass = bypass
    eqProcessor.bitPerfectBypass = bypass
    volumeBalanceProcessor.bitPerfectBypass = bypass
    softKneeLimiterProcessor.bitPerfectBypass = bypass
    visualizerTapProcessor.bitPerfectBypass = bypass
    outputDitherProcessor.bitPerfectBypass = bypass
  }

  fun applyDspSettings(settings: DspSettings) {
    val safe = settings.sanitized()
    replayGainProcessor.setConfig(safe.replayGainMode, safe.replayGainPreampDb)
    softKneeLimiterProcessor.enabled = safe.limiterEnabled
    outputDitherProcessor.mode = safe.outputDitherMode
  }

  fun applyParametricEqState(state: ParametricEqState) {
    parametricEqProcessor.updateState(state)
  }

  fun applyEqualizerState(state: EqualizerState) {
    eqProcessor.updateEqualizerState(state)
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

  fun resetVisualizer() {
    visualizerTapProcessor.resetVisualizer()
  }
}
