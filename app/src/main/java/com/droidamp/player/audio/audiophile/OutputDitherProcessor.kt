package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.domain.model.OutputDitherMode
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Output boundary stage of DroidAmp's DSP pipeline.
 *
 * - In native 32-bit float sink mode (`!quantizeToPcm16`): acts as final safety clamp (`[-1f, 1f]`)
 *   downstream of [VisualizerTapProcessor] / [TruePeakDetector] so internal float headroom is
 *   preserved through RG -> PEQ -> GEQ -> Vol while still keeping OS AudioTrack values bounded.
 * - When targeting 16-bit integer output ([quantizeToPcm16] = `true`): applies uncorrelated L/R
 *   [SplitMix64] TPDF dither (`AUTO_TPDF` default) or TPDF + 1st-order error-feedback noise shaping
 *   ([OutputDitherMode.TPDF_NOISE_SHAPED]) with zero steady-state allocations.
 * - Cleanly bypassed (`NOT_SET`) in USB Bit-Perfect mode ([bitPerfectBypass] = `true`).
 */
@OptIn(UnstableApi::class)
class OutputDitherProcessor : BaseAudioProcessor() {
  @Volatile
  var mode: OutputDitherMode = OutputDitherMode.AUTO_TPDF

  @Volatile
  var bitPerfectBypass: Boolean = false

  @Volatile
  var quantizeToPcm16: Boolean = false

  private var errorState: DoubleArray = DoubleArray(0)
  private var prngStates: LongArray = LongArray(0)

  override fun onConfigure(
    inputAudioFormat: AudioProcessor.AudioFormat,
  ): AudioProcessor.AudioFormat {
    val valid =
      inputAudioFormat.sampleRate > 0 &&
        inputAudioFormat.channelCount > 0 &&
        (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
          inputAudioFormat.encoding == C.ENCODING_PCM_16BIT)
    if (!valid) {
      throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
    }

    if (bitPerfectBypass) {
      errorState = DoubleArray(0)
      prngStates = LongArray(0)
      return AudioProcessor.AudioFormat.NOT_SET
    }

    val channels = inputAudioFormat.channelCount
    if (errorState.size != channels) {
      errorState = DoubleArray(channels)
      prngStates =
        LongArray(channels) { ch ->
          0x9E3779B97F4A7C15UL.toLong() xor ((ch + 1).toLong() * 0xBF58476D1CE4E5B9UL.toLong())
        }
    } else {
      errorState.fill(0.0)
    }

    val targetEncoding =
      if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT &&
        quantizeToPcm16 &&
        AudiophileFeatureFlags.ENABLE_OUTPUT_DITHER
      ) {
        C.ENCODING_PCM_16BIT
      } else {
        inputAudioFormat.encoding
      }

    return AudioProcessor.AudioFormat(
      inputAudioFormat.sampleRate,
      channels,
      targetEncoding,
    )
  }

  override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
    errorState.fill(0.0)
  }

  override fun onReset() {
    errorState = DoubleArray(0)
    prngStates = LongArray(0)
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining <= 0) return

    val inEncoding = inputAudioFormat.encoding
    val outEncoding = outputAudioFormat.encoding
    val channels = inputAudioFormat.channelCount

    if (inEncoding == C.ENCODING_PCM_FLOAT && outEncoding == C.ENCODING_PCM_16BIT) {
      val bytesPerFrame = channels * 4
      val frameCount = remaining / bytesPerFrame
      if (frameCount <= 0) return
      val out = replaceOutputBuffer(frameCount * channels * 2)
      val activeMode =
        if (AudiophileFeatureFlags.ENABLE_OUTPUT_DITHER) mode else OutputDitherMode.OFF

      for (frame in 0 until frameCount) {
        for (ch in 0 until channels) {
          val x = inputBuffer.getFloat().toDouble()
          val quantized = quantizeSampleToPcm16(x, ch, activeMode)
          out.putShort(quantized)
        }
      }
      out.flip()
      return
    }

    if (inEncoding == C.ENCODING_PCM_FLOAT) {
      val sampleCount = remaining / 4
      if (sampleCount <= 0) return
      val out = replaceOutputBuffer(sampleCount * 4)
      for (i in 0 until sampleCount) {
        val sample = inputBuffer.getFloat()
        out.putFloat(if (sample.isFinite()) sample.coerceIn(-1.0f, 1.0f) else 0f)
      }
      out.flip()
      return
    }

    // PCM_16BIT pass-through
    val out = replaceOutputBuffer(remaining)
    if (inputBuffer.order() == out.order()) {
      out.put(inputBuffer)
    } else {
      val sampleCount = remaining / 2
      for (i in 0 until sampleCount) {
        out.putShort(inputBuffer.getShort())
      }
    }
    out.flip()
  }

  private fun quantizeSampleToPcm16(
    inputNormalized: Double,
    channel: Int,
    activeMode: OutputDitherMode,
  ): Short {
    val scaled = inputNormalized * PCM_16_SCALE
    return when (activeMode) {
      OutputDitherMode.OFF -> {
        scaled.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
      }
      OutputDitherMode.AUTO_TPDF -> {
        val tpdf = nextTpdf(channel)
        (scaled + tpdf)
          .roundToInt()
          .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
          .toShort()
      }
      OutputDitherMode.TPDF_NOISE_SHAPED -> {
        val prevErr = errorState[channel]
        // First-order moderate noise shaping (-0.5 * e[n-1]) pushes quantization noise gently high
        val shapedInput = scaled - 0.5 * prevErr
        val tpdf = nextTpdf(channel)
        val qInt =
          (shapedInput + tpdf)
            .roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        errorState[channel] = (qInt.toDouble() - shapedInput).coerceIn(-2.0, 2.0)
        qInt.toShort()
      }
    }
  }

  /**
   * Returns triangular PDF value in `(-1.0, +1.0)` LSB units via difference of two independent
   * uniform draws from SplitMix64 on [prngStates] for [channel].
   */
  private fun nextTpdf(channel: Int): Double {
    val u1 = nextUniform0To1(channel)
    val u2 = nextUniform0To1(channel)
    return u1 - u2
  }

  private fun nextUniform0To1(channel: Int): Double {
    var z = prngStates[channel] + 0x9E3779B97F4A7C15UL.toLong()
    prngStates[channel] = z
    z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9UL.toLong()
    z = (z xor (z ushr 27)) * 0x94D049BB133111EBUL.toLong()
    z = z xor (z ushr 31)
    // Convert top 53 bits to uniform Double in [0, 1)
    return ((z ushr 11) and 0x1F_FFFF_FFFF_FFFFL).toDouble() * INV_2_POW_53
  }

  companion object {
    private const val PCM_16_SCALE = 32768.0
    private const val INV_2_POW_53 = 1.0 / (1L shl 53).toDouble()
  }
}
