package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Entry stage of DroidAmp's audiophile DSP pipeline.
 * Upgrades integer PCM sources (16-bit, 24-bit LE/BE, 32-bit LE/BE) and native 32-bit float
 * to a single unclamped internal [C.ENCODING_PCM_FLOAT] bus with zero inter-stage quantization.
 *
 * When [bitPerfectBypass] is true (or [AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE] is false),
 * [onConfigure] returns [AudioProcessor.AudioFormat.NOT_SET] so Media3 skips this processor
 * with zero copies.
 */
@OptIn(UnstableApi::class)
class FloatPipelineNormalizerProcessor : BaseAudioProcessor() {
  @Volatile
  var bitPerfectBypass: Boolean = false

  @Volatile
  var lastSourceEncoding: Int = C.ENCODING_INVALID
    private set

  @Volatile
  var lastSourceSampleRateHz: Int = 0
    private set

  @Volatile
  var lastSourceChannelCount: Int = 0
    private set

  override fun onConfigure(
    inputAudioFormat: AudioProcessor.AudioFormat,
  ): AudioProcessor.AudioFormat {
    val supported =
      inputAudioFormat.sampleRate > 0 &&
        inputAudioFormat.channelCount > 0 &&
        isSupportedPcmEncoding(inputAudioFormat.encoding)
    if (!supported) {
      throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
    }

    lastSourceEncoding = inputAudioFormat.encoding
    lastSourceSampleRateHz = inputAudioFormat.sampleRate
    lastSourceChannelCount = inputAudioFormat.channelCount

    if (bitPerfectBypass || !AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE) {
      return AudioProcessor.AudioFormat.NOT_SET
    }

    return AudioProcessor.AudioFormat(
      inputAudioFormat.sampleRate,
      inputAudioFormat.channelCount,
      C.ENCODING_PCM_FLOAT,
    )
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining <= 0) return

    when (inputAudioFormat.encoding) {
      C.ENCODING_PCM_FLOAT -> {
        val sampleCount = remaining / 4
        if (sampleCount <= 0) return
        val out = replaceOutputBuffer(sampleCount * 4)
        if (inputBuffer.order() == out.order()) {
          out.put(inputBuffer)
        } else {
          for (i in 0 until sampleCount) {
            out.putFloat(inputBuffer.getFloat())
          }
        }
        out.flip()
      }
      C.ENCODING_PCM_16BIT -> {
        val sampleCount = remaining / 2
        if (sampleCount <= 0) return
        val out = replaceOutputBuffer(sampleCount * 4)
        for (i in 0 until sampleCount) {
          val sample = inputBuffer.getShort()
          out.putFloat(sample.toFloat() * INV_PCM_16_SCALE)
        }
        out.flip()
      }
      C.ENCODING_PCM_24BIT -> {
        val sampleCount = remaining / 3
        if (sampleCount <= 0) return
        val out = replaceOutputBuffer(sampleCount * 4)
        for (i in 0 until sampleCount) {
          val b0 = inputBuffer.get().toInt() and 0xFF
          val b1 = inputBuffer.get().toInt() and 0xFF
          val b2 = inputBuffer.get().toInt() // keep sign bit
          val int24 = b0 or (b1 shl 8) or (b2 shl 16)
          out.putFloat((int24.toDouble() * INV_PCM_24_SCALE).toFloat())
        }
        out.flip()
      }
      C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
        val sampleCount = remaining / 3
        if (sampleCount <= 0) return
        val out = replaceOutputBuffer(sampleCount * 4)
        for (i in 0 until sampleCount) {
          val b0 = inputBuffer.get().toInt() // keep sign bit
          val b1 = inputBuffer.get().toInt() and 0xFF
          val b2 = inputBuffer.get().toInt() and 0xFF
          val int24 = (b0 shl 16) or (b1 shl 8) or b2
          out.putFloat((int24.toDouble() * INV_PCM_24_SCALE).toFloat())
        }
        out.flip()
      }
      C.ENCODING_PCM_32BIT -> {
        val sampleCount = remaining / 4
        if (sampleCount <= 0) return
        val out = replaceOutputBuffer(sampleCount * 4)
        val isNativeLe = inputBuffer.order() == ByteOrder.LITTLE_ENDIAN
        for (i in 0 until sampleCount) {
          val int32 =
            if (isNativeLe) {
              inputBuffer.getInt()
            } else {
              val b0 = inputBuffer.get().toInt() and 0xFF
              val b1 = inputBuffer.get().toInt() and 0xFF
              val b2 = inputBuffer.get().toInt() and 0xFF
              val b3 = inputBuffer.get().toInt()
              b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
            }
          out.putFloat((int32.toDouble() * INV_PCM_32_SCALE).toFloat())
        }
        out.flip()
      }
      C.ENCODING_PCM_32BIT_BIG_ENDIAN -> {
        val sampleCount = remaining / 4
        if (sampleCount <= 0) return
        val out = replaceOutputBuffer(sampleCount * 4)
        val isNativeBe = inputBuffer.order() == ByteOrder.BIG_ENDIAN
        for (i in 0 until sampleCount) {
          val int32 =
            if (isNativeBe) {
              inputBuffer.getInt()
            } else {
              val b0 = inputBuffer.get().toInt()
              val b1 = inputBuffer.get().toInt() and 0xFF
              val b2 = inputBuffer.get().toInt() and 0xFF
              val b3 = inputBuffer.get().toInt() and 0xFF
              (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            }
          out.putFloat((int32.toDouble() * INV_PCM_32_SCALE).toFloat())
        }
        out.flip()
      }
    }
  }

  override fun onReset() {
    lastSourceEncoding = C.ENCODING_INVALID
    lastSourceSampleRateHz = 0
    lastSourceChannelCount = 0
  }

  companion object {
    private const val INV_PCM_16_SCALE = 1.0f / 32768.0f
    private const val INV_PCM_24_SCALE = 1.0 / 8388608.0
    private const val INV_PCM_32_SCALE = 1.0 / 2147483648.0

    fun isSupportedPcmEncoding(encoding: Int): Boolean =
      encoding == C.ENCODING_PCM_16BIT ||
        encoding == C.ENCODING_PCM_24BIT ||
        encoding == C.ENCODING_PCM_24BIT_BIG_ENDIAN ||
        encoding == C.ENCODING_PCM_32BIT ||
        encoding == C.ENCODING_PCM_32BIT_BIG_ENDIAN ||
        encoding == C.ENCODING_PCM_FLOAT
  }
}
