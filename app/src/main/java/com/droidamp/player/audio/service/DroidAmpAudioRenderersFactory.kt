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
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags

/**
 * Custom Media3 RenderersFactory injecting DroidAmp's inline PCM AudioProcessor chain
 * into DefaultAudioSink and enabling 32-bit float sink output when Audiophile Float Pipeline
 * is active (disabled cleanly in Bit-Perfect USB mode).
 */
@OptIn(UnstableApi::class)
class DroidAmpAudioRenderersFactory @JvmOverloads constructor(
  context: Context,
  private val dspChain: DroidAmpDspChain,
  private val lowLatencyPcmBuffer: Boolean = false,
  private val bitPerfectBypass: Boolean = false,
) : DefaultRenderersFactory(context) {
  @Suppress("DEPRECATION")
  override fun buildAudioSink(
    context: Context,
    enableFloatOutput: Boolean,
    enableAudioOutputPlaybackParams: Boolean,
  ): AudioSink {
    val useFloatSink =
      enableFloatOutput || (AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE && !bitPerfectBypass)
    val builder =
      DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(useFloatSink)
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
    return builder.build()
  }
}

/**
 * Supplies DroidAmp's custom DSP processors directly to [DefaultAudioSink] without appending
 * Media3's [androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor] or
 * [androidx.media3.common.audio.SonicAudioProcessor], which reject 32-bit float PCM output.
 */
@OptIn(UnstableApi::class)
private class DroidAmpAudioProcessorChain(
  private val processors: Array<AudioProcessor>,
) : AudioProcessorChain {
  override fun getAudioProcessors(): Array<AudioProcessor> = processors

  override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters =
    PlaybackParameters.DEFAULT

  override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean = false

  override fun getMediaDuration(playoutDuration: Long): Long = playoutDuration

  override fun getSkippedOutputFrameCount(): Long = 0L
}
