package com.droidamp.player.audio.service

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider

/**
 * Custom Media3 RenderersFactory injecting DroidAmp's inline PCM AudioProcessor chain
 * into [DefaultAudioSink].
 *
 * Media3's [DefaultAudioSink] keeps float output disabled here (`setEnableFloatOutput(false)`) so
 * [DefaultAudioSink.configure] does not take its `shouldUseFloatOutput()` fast-path that bypasses
 * `audioProcessorChain.getAudioProcessors()`, and `MediaCodecAudioRenderer` does not request
 * direct `PCM_FLOAT` output that would trigger that bypass. Inside the chain,
 * [com.droidamp.player.audio.audiophile.FloatPipelineNormalizerProcessor] promotes decoded PCM to
 * 32-bit float (`C.ENCODING_PCM_FLOAT`) and [com.droidamp.player.audio.audiophile.OutputDitherProcessor]
 * emits native 32-bit float to `AudioTrack` unless Bit-Perfect USB bypass is active.
 */
@OptIn(UnstableApi::class)
class DroidAmpAudioRenderersFactory @JvmOverloads constructor(
  context: Context,
  private val dspChain: DroidAmpDspChain,
  private val lowLatencyPcmBuffer: Boolean = false,
  @Suppress("unused") private val bitPerfectBypass: Boolean = false,
) : DefaultRenderersFactory(context) {
  @Suppress("DEPRECATION")
  override fun buildAudioSink(
    context: Context,
    enableFloatOutput: Boolean,
    enableAudioOutputPlaybackParams: Boolean,
  ): AudioSink =
    configureAudioSinkBuilder(
      builder = DefaultAudioSink.Builder(context),
      dspChain = dspChain,
      lowLatencyPcmBuffer = lowLatencyPcmBuffer,
      enableAudioOutputPlaybackParams = enableAudioOutputPlaybackParams,
    ).build()

  companion object {
    internal const val ENABLE_MEDIA3_SINK_FLOAT_OUTPUT: Boolean = false

    @Suppress("DEPRECATION")
    internal fun configureAudioSinkBuilder(
      builder: DefaultAudioSink.Builder,
      dspChain: DroidAmpDspChain,
      lowLatencyPcmBuffer: Boolean,
      enableAudioOutputPlaybackParams: Boolean,
    ): DefaultAudioSink.Builder {
      // Never enable DefaultAudioSink's built-in float output flag: in Media3 1.11.1,
      // DefaultAudioSink.shouldUseFloatOutput() skips audioProcessorChain completely when true,
      // which bypasses DroidAmpDspChain (EQ, PEQ, ReplayGain, limiter, visualizer).
      builder
        .setEnableFloatOutput(ENABLE_MEDIA3_SINK_FLOAT_OUTPUT)
        .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
        .setAudioProcessorChain(DroidAmpAudioProcessorChain(dspChain.asArray()))
      if (lowLatencyPcmBuffer) {
        builder.setAudioTrackBufferSizeProvider(
          DefaultAudioTrackBufferSizeProvider.Builder()
            .setMinPcmBufferDurationUs(75_000)
            .setMaxPcmBufferDurationUs(150_000)
            .setPcmBufferMultiplicationFactor(2)
            .build(),
        )
      }
      return builder
    }
  }
}

/**
 * Supplies DroidAmp's custom DSP processors directly to [DefaultAudioSink] without appending
 * Media3's [androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor] or
 * [androidx.media3.common.audio.SonicAudioProcessor], which reject 32-bit float PCM output.
 */
@OptIn(UnstableApi::class)
internal class DroidAmpAudioProcessorChain(
  private val processors: Array<AudioProcessor>,
) : AudioProcessorChain {
  override fun getAudioProcessors(): Array<AudioProcessor> = processors

  override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters =
    PlaybackParameters.DEFAULT

  override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean = false

  override fun getMediaDuration(playoutDuration: Long): Long = playoutDuration

  override fun getSkippedOutputFrameCount(): Long = 0L
}
