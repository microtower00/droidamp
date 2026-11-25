package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Zero-allocation 2.5 ms lookahead soft-knee mastering limiter.
 *
 * - OFF by default ([enabled] = `false`) to preserve classic Winamp hard-clip behavior until enabled.
 * - Bit-transparent unity gain (`1.0f`) whenever input peak stays below `-1.0 dBFS`.
 * - Smooth C1 asymptotic soft-knee compression converging strictly below `-0.1 dBFS` ([CEILING_LINEAR]).
 * - Stereo/multi-channel linked envelope so left/right soundstage image never tilts on peaks.
 */
@OptIn(UnstableApi::class)
class SoftKneeLimiterProcessor : BaseAudioProcessor() {
  @Volatile
  var enabled: Boolean = false

  @Volatile
  var bitPerfectBypass: Boolean = false

  @Volatile
  var abTrueBypass: Boolean = false

  @Volatile
  var currentGainReductionDb: Float = 0f
    private set

  // Preallocated on onConfigure(); owned strictly by the audio render thread.
  private var delayBuffer: FloatArray = FloatArray(0)
  private var delayFrames: Int = 0
  private var writeFrameCursor: Int = 0
  private var filledDelayFrames: Int = 0

  // Fixed-capacity monotone sliding-window maximum deque over lookahead frames (0 allocations).
  private var peakWindowRing: FloatArray = FloatArray(0)
  private var dequeFrameIndices: LongArray = LongArray(0)
  private var dequeValues: FloatArray = FloatArray(0)
  private var dequeHead: Int = 0
  private var dequeSize: Int = 0
  private var totalFramesEnqueued: Long = 0L

  private var envelopePeak: Float = 0f
  private var releaseCoeff: Float = 0.99f
  private var drainingTail: Boolean = false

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

    if (bitPerfectBypass || !AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER) {
      resetInternalBuffers()
      return AudioProcessor.AudioFormat.NOT_SET
    }

    val sr = inputAudioFormat.sampleRate
    val ch = inputAudioFormat.channelCount
    delayFrames = ((sr * LOOKAHEAD_MS) / 1000.0).roundToInt().coerceAtLeast(1)
    delayBuffer = FloatArray(delayFrames * ch)
    peakWindowRing = FloatArray(delayFrames)
    dequeFrameIndices = LongArray(delayFrames + 2)
    dequeValues = FloatArray(delayFrames + 2)
    releaseCoeff = exp(-1.0 / ((RELEASE_MS / 1000.0) * sr.toDouble())).toFloat()
    resetStateOnly()
    return inputAudioFormat
  }

  override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
    resetStateOnly()
  }

  override fun onReset() {
    resetInternalBuffers()
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining <= 0) return

    val channels = inputAudioFormat.channelCount
    val encoding = inputAudioFormat.encoding
    if (!enabled || abTrueBypass || !AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER || delayFrames <= 0) {
      currentGainReductionDb = 0f
      copyPassThrough(inputBuffer, remaining, encoding)
      return
    }

    if (encoding != C.ENCODING_PCM_FLOAT) {
      // Upstream FloatPipelineNormalizerProcessor converts integer PCM to PCM_FLOAT when active;
      // fall back cleanly without modifying legacy 16-bit test frames.
      currentGainReductionDb = 0f
      copyPassThrough(inputBuffer, remaining, encoding)
      return
    }

    val bytesPerFrame = channels * 4
    val frameCount = remaining / bytesPerFrame
    if (frameCount <= 0) return

    val out = replaceOutputBuffer(frameCount * bytesPerFrame)
    var minGain = 1.0f

    for (frame in 0 until frameCount) {
      var framePeak = 0f
      val delayOffset = writeFrameCursor * channels

      // Read oldest delayed frame while replacing delay slot with incoming frame
      if (filledDelayFrames < delayFrames) {
        // Warm-up lookahead fill: push incoming samples into delay line & emit silence until delay fills.
        for (ch in 0 until channels) {
          val incoming = inputBuffer.getFloat()
          delayBuffer[delayOffset + ch] = incoming
          val a = abs(incoming)
          if (a > framePeak) framePeak = a
          out.putFloat(0f)
        }
        pushWindowPeak(framePeak)
        filledDelayFrames++
      } else {
        var delayedGain = computeGainLocked()
        if (delayedGain < minGain) minGain = delayedGain
        for (ch in 0 until channels) {
          val delayed = delayBuffer[delayOffset + ch]
          val incoming = inputBuffer.getFloat()
          delayBuffer[delayOffset + ch] = incoming
          val a = abs(incoming)
          if (a > framePeak) framePeak = a
          val limited = (delayed * delayedGain).coerceIn(-CEILING_LINEAR, CEILING_LINEAR)
          out.putFloat(limited)
        }
        pushWindowPeak(framePeak)
      }

      writeFrameCursor++
      if (writeFrameCursor >= delayFrames) writeFrameCursor = 0
    }

    currentGainReductionDb =
      if (minGain < 0.9999f) {
        (-20.0 * log10(minGain.toDouble())).toFloat().coerceAtLeast(0f)
      } else {
        0f
      }
    out.flip()
  }

  override fun onQueueEndOfStream() {
    if (!enabled || !AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER || filledDelayFrames <= 0) {
      drainingTail = false
      return
    }
    drainingTail = true
    val channels = inputAudioFormat.channelCount
    val framesToDrain = filledDelayFrames
    val out = replaceOutputBuffer(framesToDrain * channels * 4)
    val startReadCursor =
      if (filledDelayFrames < delayFrames) 0 else writeFrameCursor
    for (i in 0 until framesToDrain) {
      val idx = (startReadCursor + i) % delayFrames
      val gain = computeGainLocked()
      val base = idx * channels
      for (ch in 0 until channels) {
        out.putFloat((delayBuffer[base + ch] * gain).coerceIn(-CEILING_LINEAR, CEILING_LINEAR))
      }
      pushWindowPeak(0f)
    }
    resetStateOnly()
    out.flip()
  }

  private fun computeGainLocked(): Float {
    val futurePeak = if (dequeSize > 0) dequeValues[dequeHead] else 0f
    envelopePeak = max(futurePeak, envelopePeak * releaseCoeff)
    if (envelopePeak <= THRESHOLD_LINEAR) {
      return 1.0f
    }
    val inDb = 20.0 * ln(envelopePeak.toDouble()) / LN10
    val overDb = inDb - THRESHOLD_DB
    val outDb = THRESHOLD_DB + HEADROOM_DB * (overDb / (overDb + HEADROOM_DB))
    val targetLinear = 10.0.pow(outDb / 20.0)
    return (targetLinear / envelopePeak.toDouble()).toFloat().coerceIn(0f, 1.0f)
  }

  private fun pushWindowPeak(peak: Float) {
    val cap = dequeValues.size
    val expiredBefore = totalFramesEnqueued - delayFrames.toLong() + 1L
    while (dequeSize > 0 && dequeFrameIndices[dequeHead] < expiredBefore) {
      dequeHead = (dequeHead + 1) % cap
      dequeSize--
    }
    while (dequeSize > 0) {
      val tailIdx = (dequeHead + dequeSize - 1) % cap
      if (dequeValues[tailIdx] <= peak) {
        dequeSize--
      } else {
        break
      }
    }
    val insertIdx = (dequeHead + dequeSize) % cap
    dequeFrameIndices[insertIdx] = totalFramesEnqueued
    dequeValues[insertIdx] = peak
    dequeSize++
    totalFramesEnqueued++
  }

  private fun copyPassThrough(
    inputBuffer: ByteBuffer,
    remaining: Int,
    encoding: Int,
  ) {
    val out = replaceOutputBuffer(remaining)
    if (inputBuffer.order() == out.order()) {
      out.put(inputBuffer)
    } else if (encoding == C.ENCODING_PCM_16BIT) {
      val n = remaining / 2
      for (i in 0 until n) out.putShort(inputBuffer.getShort())
    } else {
      val n = remaining / 4
      for (i in 0 until n) out.putFloat(inputBuffer.getFloat())
    }
    out.flip()
  }

  private fun resetStateOnly() {
    delayBuffer.fill(0f)
    peakWindowRing.fill(0f)
    writeFrameCursor = 0
    filledDelayFrames = 0
    dequeHead = 0
    dequeSize = 0
    totalFramesEnqueued = 0L
    envelopePeak = 0f
    currentGainReductionDb = 0f
    drainingTail = false
  }

  private fun resetInternalBuffers() {
    delayBuffer = FloatArray(0)
    peakWindowRing = FloatArray(0)
    dequeFrameIndices = LongArray(0)
    dequeValues = FloatArray(0)
    delayFrames = 0
    writeFrameCursor = 0
    filledDelayFrames = 0
    dequeHead = 0
    dequeSize = 0
    totalFramesEnqueued = 0L
    envelopePeak = 0f
    currentGainReductionDb = 0f
    drainingTail = false
  }

  companion object {
    const val LOOKAHEAD_MS = 2.5
    const val RELEASE_MS = 60.0
    const val THRESHOLD_DB = -1.0
    const val CEILING_DB = -0.1
    private const val HEADROOM_DB = CEILING_DB - THRESHOLD_DB // 0.9 dB
    val THRESHOLD_LINEAR: Float = 10.0.pow(THRESHOLD_DB / 20.0).toFloat()
    val CEILING_LINEAR: Float = 10.0.pow(CEILING_DB / 20.0).toFloat()
    private val LN10 = ln(10.0)
  }
}
