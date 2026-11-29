package com.droidamp.player.audio.dsp

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.WinampEqSpec
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
class WinampTenBandEqProcessor : BaseAudioProcessor() {
  private class EqSnapshot(
    val enabled: Boolean,
    val preampLinear: Double,
    val b0: DoubleArray,
    val b1: DoubleArray,
    val b2: DoubleArray,
    val a1: DoubleArray,
    val a2: DoubleArray,
    val activeCount: Int,
    val activeIndices: IntArray,
    val activeB0: DoubleArray,
    val activeB1: DoubleArray,
    val activeB2: DoubleArray,
    val activeA1: DoubleArray,
    val activeA2: DoubleArray,
    val isUnity: Boolean,
  ) {
    companion object {
      val BYPASS =
        EqSnapshot(
          enabled = false,
          preampLinear = 1.0,
          b0 = DoubleArray(WinampEqSpec.BAND_COUNT) { 1.0 },
          b1 = DoubleArray(WinampEqSpec.BAND_COUNT),
          b2 = DoubleArray(WinampEqSpec.BAND_COUNT),
          a1 = DoubleArray(WinampEqSpec.BAND_COUNT),
          a2 = DoubleArray(WinampEqSpec.BAND_COUNT),
          activeCount = 0,
          activeIndices = IntArray(0),
          activeB0 = DoubleArray(0),
          activeB1 = DoubleArray(0),
          activeB2 = DoubleArray(0),
          activeA1 = DoubleArray(0),
          activeA2 = DoubleArray(0),
          isUnity = true,
        )
    }
  }

  private val coeffLock = Any()
  private var latestState: EqualizerState = EqualizerState()
  private var configuredSampleRateHz: Int = 0

  @Volatile
  var bitPerfectBypass: Boolean = false

  @Volatile
  var abTrueBypass: Boolean = false

  @Volatile
  private var activeSnapshot: EqSnapshot = EqSnapshot.BYPASS

  // Owned exclusively by the audio render thread (or lifecycle methods when pipeline is idle).
  private var z1: DoubleArray = DoubleArray(0)
  private var z2: DoubleArray = DoubleArray(0)
  private val curB0 = DoubleArray(WinampEqSpec.BAND_COUNT) { 1.0 }
  private val curB1 = DoubleArray(WinampEqSpec.BAND_COUNT)
  private val curB2 = DoubleArray(WinampEqSpec.BAND_COUNT)
  private val curA1 = DoubleArray(WinampEqSpec.BAND_COUNT)
  private val curA2 = DoubleArray(WinampEqSpec.BAND_COUNT)
  private var curPreampLinear: Double = 1.0
  private var lastAppliedSnapshot: EqSnapshot = EqSnapshot.BYPASS
  private var rampSamplesRemaining: Int = 0
  private var wasBypassed: Boolean = true

  fun updateEqualizerState(state: EqualizerState) {
    synchronized(coeffLock) {
      latestState = state
      if (configuredSampleRateHz > 0) {
        activeSnapshot = buildSnapshot(state, configuredSampleRateHz)
      }
    }
  }

  override fun onConfigure(
    inputAudioFormat: AudioProcessor.AudioFormat,
  ): AudioProcessor.AudioFormat {
    val valid =
      inputAudioFormat.sampleRate > 0 &&
        inputAudioFormat.channelCount > 0 &&
        (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
          inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT)
    if (!valid) {
      throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
    }

    if (bitPerfectBypass) {
      z1 = DoubleArray(0)
      z2 = DoubleArray(0)
      wasBypassed = true
      return AudioProcessor.AudioFormat.NOT_SET
    }

    val stateSize = inputAudioFormat.channelCount * WinampEqSpec.BAND_COUNT
    if (z1.size != stateSize) {
      z1 = DoubleArray(stateSize)
      z2 = DoubleArray(stateSize)
    } else {
      z1.fill(0.0)
      z2.fill(0.0)
    }
    wasBypassed = true

    synchronized(coeffLock) {
      configuredSampleRateHz = inputAudioFormat.sampleRate
      val snap = buildSnapshot(latestState, inputAudioFormat.sampleRate)
      activeSnapshot = snap
      snapCurrentCoeffsTo(snap)
    }

    return inputAudioFormat
  }

  override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
    z1.fill(0.0)
    z2.fill(0.0)
    wasBypassed = true
    snapCurrentCoeffsTo(activeSnapshot)
  }

  override fun onReset() {
    z1 = DoubleArray(0)
    z2 = DoubleArray(0)
    wasBypassed = true
    lastAppliedSnapshot = EqSnapshot.BYPASS
    rampSamplesRemaining = 0
    synchronized(coeffLock) {
      configuredSampleRateHz = 0
      activeSnapshot = EqSnapshot.BYPASS
    }
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining <= 0) return

    val snapshot = activeSnapshot
    val encoding = inputAudioFormat.encoding
    val channels = inputAudioFormat.channelCount

    if (!snapshot.enabled || snapshot.isUnity || abTrueBypass) {
      wasBypassed = true
      snapCurrentCoeffsTo(snapshot)
      copyPassThrough(inputBuffer, remaining, encoding)
      return
    }

    if (wasBypassed) {
      z1.fill(0.0)
      z2.fill(0.0)
      wasBypassed = false
      snapCurrentCoeffsTo(snapshot)
    } else if (lastAppliedSnapshot !== snapshot) {
      lastAppliedSnapshot = snapshot
      rampSamplesRemaining = ((configuredSampleRateHz * RAMP_MS) / 1000).coerceAtLeast(1)
    }

    when (encoding) {
      C.ENCODING_PCM_16BIT -> {
        val bytesPerFrame = channels * 2
        val frameCount = remaining / bytesPerFrame
        if (frameCount <= 0) return
        val out = replaceOutputBuffer(frameCount * bytesPerFrame)
        val rampFrames = minOf(frameCount, rampSamplesRemaining)
        for (frame in 0 until rampFrames) {
          stepRampTowards(snapshot)
          for (ch in 0 until channels) {
            val normalized = inputBuffer.getShort().toDouble() * INV_PCM_16_SCALE
            val processed = processRampingSample(normalized, ch)
            val quantized =
              (processed * PCM_16_SCALE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            out.putShort(quantized)
          }
        }
        if (rampFrames < frameCount) {
          val preamp = snapshot.preampLinear
          val activeCount = snapshot.activeCount
          val activeIdx = snapshot.activeIndices
          val ab0 = snapshot.activeB0
          val ab1 = snapshot.activeB1
          val ab2 = snapshot.activeB2
          val aa1 = snapshot.activeA1
          val aa2 = snapshot.activeA2
          val lz1 = z1
          val lz2 = z2
          for (frame in rampFrames until frameCount) {
            for (ch in 0 until channels) {
              val normalized = inputBuffer.getShort().toDouble() * INV_PCM_16_SCALE
              val processed =
                processSteadySample(
                  normalized,
                  ch * WinampEqSpec.BAND_COUNT,
                  preamp,
                  activeCount,
                  activeIdx,
                  ab0,
                  ab1,
                  ab2,
                  aa1,
                  aa2,
                  lz1,
                  lz2,
                )
              val quantized =
                (processed * PCM_16_SCALE)
                  .roundToInt()
                  .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                  .toShort()
              out.putShort(quantized)
            }
          }
        }
        out.flip()
      }
      C.ENCODING_PCM_FLOAT -> {
        val bytesPerFrame = channels * 4
        val frameCount = remaining / bytesPerFrame
        if (frameCount <= 0) return
        val out = replaceOutputBuffer(frameCount * bytesPerFrame)
        val rampFrames = minOf(frameCount, rampSamplesRemaining)
        for (frame in 0 until rampFrames) {
          stepRampTowards(snapshot)
          for (ch in 0 until channels) {
            val rawSample = inputBuffer.getFloat().toDouble()
            val processed = processRampingSample(rawSample, ch)
            // Preserve unclamped float headroom inside DSP bus; OutputDither/Limiter handles ceiling.
            out.putFloat(processed.toFloat())
          }
        }
        if (rampFrames < frameCount) {
          val preamp = snapshot.preampLinear
          val activeCount = snapshot.activeCount
          val activeIdx = snapshot.activeIndices
          val ab0 = snapshot.activeB0
          val ab1 = snapshot.activeB1
          val ab2 = snapshot.activeB2
          val aa1 = snapshot.activeA1
          val aa2 = snapshot.activeA2
          val lz1 = z1
          val lz2 = z2
          for (frame in rampFrames until frameCount) {
            for (ch in 0 until channels) {
              val rawSample = inputBuffer.getFloat().toDouble()
              val processed =
                processSteadySample(
                  rawSample,
                  ch * WinampEqSpec.BAND_COUNT,
                  preamp,
                  activeCount,
                  activeIdx,
                  ab0,
                  ab1,
                  ab2,
                  aa1,
                  aa2,
                  lz1,
                  lz2,
                )
              out.putFloat(processed.toFloat())
            }
          }
        }
        out.flip()
      }
    }
  }

  private fun stepRampTowards(snapshot: EqSnapshot) {
    val rem = rampSamplesRemaining
    if (rem <= 0) return
    val alpha = 1.0 / rem.toDouble()
    curPreampLinear += (snapshot.preampLinear - curPreampLinear) * alpha
    for (band in 0 until WinampEqSpec.BAND_COUNT) {
      curB0[band] += (snapshot.b0[band] - curB0[band]) * alpha
      curB1[band] += (snapshot.b1[band] - curB1[band]) * alpha
      curB2[band] += (snapshot.b2[band] - curB2[band]) * alpha
      curA1[band] += (snapshot.a1[band] - curA1[band]) * alpha
      curA2[band] += (snapshot.a2[band] - curA2[band]) * alpha
    }
    rampSamplesRemaining = rem - 1
  }

  private fun snapCurrentCoeffsTo(snapshot: EqSnapshot) {
    lastAppliedSnapshot = snapshot
    rampSamplesRemaining = 0
    curPreampLinear = snapshot.preampLinear
    for (band in 0 until WinampEqSpec.BAND_COUNT) {
      curB0[band] = snapshot.b0[band]
      curB1[band] = snapshot.b1[band]
      curB2[band] = snapshot.b2[band]
      curA1[band] = snapshot.a1[band]
      curA2[band] = snapshot.a2[band]
    }
  }

  private fun processRampingSample(
    inputSample: Double,
    channelIndex: Int,
  ): Double {
    var x = inputSample * curPreampLinear
    val stateOffset = channelIndex * WinampEqSpec.BAND_COUNT
    for (band in 0 until WinampEqSpec.BAND_COUNT) {
      val idx = stateOffset + band
      val curZ1 = z1[idx]
      val curZ2 = z2[idx]
      val y = curB0[band] * x + curZ1
      var nz1 = curB1[band] * x - curA1[band] * y + curZ2
      var nz2 = curB2[band] * x - curA2[band] * y
      if (abs(nz1) < BiquadFilter.DENORMAL_THRESHOLD) nz1 = 0.0
      if (abs(nz2) < BiquadFilter.DENORMAL_THRESHOLD) nz2 = 0.0
      z1[idx] = nz1
      z2[idx] = nz2
      x = y
    }
    return x
  }

  private fun processSteadySample(
    inputSample: Double,
    stateOffset: Int,
    preamp: Double,
    activeCount: Int,
    activeIdx: IntArray,
    ab0: DoubleArray,
    ab1: DoubleArray,
    ab2: DoubleArray,
    aa1: DoubleArray,
    aa2: DoubleArray,
    lz1: DoubleArray,
    lz2: DoubleArray,
  ): Double {
    var x = inputSample * preamp
    for (k in 0 until activeCount) {
      val idx = stateOffset + activeIdx[k]
      val y = ab0[k] * x + lz1[idx]
      var nz1 = ab1[k] * x - aa1[k] * y + lz2[idx]
      var nz2 = ab2[k] * x - aa2[k] * y
      if (abs(nz1) < BiquadFilter.DENORMAL_THRESHOLD) nz1 = 0.0
      if (abs(nz2) < BiquadFilter.DENORMAL_THRESHOLD) nz2 = 0.0
      lz1[idx] = nz1
      lz2[idx] = nz2
      x = y
    }
    return x
  }

  private fun copyPassThrough(
    inputBuffer: ByteBuffer,
    remaining: Int,
    encoding: Int,
  ) {
    val out = replaceOutputBuffer(remaining)
    if (inputBuffer.order() == out.order()) {
      out.put(inputBuffer)
      out.flip()
      return
    }
    when (encoding) {
      C.ENCODING_PCM_16BIT -> {
        val sampleCount = remaining / 2
        for (i in 0 until sampleCount) {
          out.putShort(inputBuffer.getShort())
        }
      }
      C.ENCODING_PCM_FLOAT -> {
        val sampleCount = remaining / 4
        for (i in 0 until sampleCount) {
          out.putFloat(inputBuffer.getFloat())
        }
      }
    }
    out.flip()
  }

  private fun buildSnapshot(
    state: EqualizerState,
    sampleRateHz: Int,
  ): EqSnapshot {
    if (!state.enabled) {
      return EqSnapshot.BYPASS
    }

    val safePreampDb =
      if (state.preampDb.isFinite()) WinampEqSpec.clampDb(state.preampDb) else 0f
    val preampUnity = abs(safePreampDb) < BiquadFilter.MIN_ACTIVE_GAIN_DB
    val preampLinear = if (preampUnity) 1.0 else 10.0.pow(safePreampDb.toDouble() / 20.0)

    val b0 = DoubleArray(WinampEqSpec.BAND_COUNT) { 1.0 }
    val b1 = DoubleArray(WinampEqSpec.BAND_COUNT)
    val b2 = DoubleArray(WinampEqSpec.BAND_COUNT)
    val a1 = DoubleArray(WinampEqSpec.BAND_COUNT)
    val a2 = DoubleArray(WinampEqSpec.BAND_COUNT)

    var activeCount = 0
    val tempIdx = IntArray(WinampEqSpec.BAND_COUNT)
    for (band in 0 until WinampEqSpec.BAND_COUNT) {
      val freqHz = WinampEqSpec.BAND_FREQUENCIES_HZ[band].toDouble()
      val gainDb = state.bandsDb.getOrElse(band) { 0f }
      val coeffs = BiquadFilter.peakingEq(sampleRateHz, freqHz, gainDb)
      if (!coeffs.isBypassed) {
        tempIdx[activeCount++] = band
        b0[band] = coeffs.b0
        b1[band] = coeffs.b1
        b2[band] = coeffs.b2
        a1[band] = coeffs.a1
        a2[band] = coeffs.a2
      }
    }

    val activeIndices = tempIdx.copyOf(activeCount)
    val activeB0 = DoubleArray(activeCount) { b0[activeIndices[it]] }
    val activeB1 = DoubleArray(activeCount) { b1[activeIndices[it]] }
    val activeB2 = DoubleArray(activeCount) { b2[activeIndices[it]] }
    val activeA1 = DoubleArray(activeCount) { a1[activeIndices[it]] }
    val activeA2 = DoubleArray(activeCount) { a2[activeIndices[it]] }

    val isUnity = preampUnity && activeCount == 0
    return EqSnapshot(
      enabled = true,
      preampLinear = preampLinear,
      b0 = b0,
      b1 = b1,
      b2 = b2,
      a1 = a1,
      a2 = a2,
      activeCount = activeCount,
      activeIndices = activeIndices,
      activeB0 = activeB0,
      activeB1 = activeB1,
      activeB2 = activeB2,
      activeA1 = activeA1,
      activeA2 = activeA2,
      isUnity = isUnity,
    )
  }

  companion object {
    private const val RAMP_MS = 10
    private const val PCM_16_SCALE = 32768.0
    private const val INV_PCM_16_SCALE = 1.0 / PCM_16_SCALE
  }
}
