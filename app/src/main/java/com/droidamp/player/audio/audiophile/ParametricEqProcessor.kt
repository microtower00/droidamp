package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.dsp.BiquadCoefficients
import com.droidamp.player.audio.dsp.BiquadFilter
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Stackable 24-band Parametric EQ (`PEQ` / AutoEQ) running upstream of Winamp's classic
 * 10-band Graphic EQ inside `DroidAmpDspChain`.
 *
 * Operates natively in unclamped 64-bit IEEE-754 filter accumulators on the 32-bit float bus,
 * executes only enabled non-unity bands, smooths parameter changes over ~10 ms to avoid zipper
 * artifacts, and cleanly bypasses on [bitPerfectBypass] or [abTrueBypass].
 */
@OptIn(UnstableApi::class)
class ParametricEqProcessor : BaseAudioProcessor() {
  private class PeqSnapshot(
    val enabled: Boolean,
    val preampLinear: Double,
    val bandCount: Int,
    val targetB0: DoubleArray,
    val targetB1: DoubleArray,
    val targetB2: DoubleArray,
    val targetA1: DoubleArray,
    val targetA2: DoubleArray,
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
        PeqSnapshot(
          enabled = false,
          preampLinear = 1.0,
          bandCount = 0,
          targetB0 = DoubleArray(PeqProfile.MAX_BANDS) { 1.0 },
          targetB1 = DoubleArray(PeqProfile.MAX_BANDS),
          targetB2 = DoubleArray(PeqProfile.MAX_BANDS),
          targetA1 = DoubleArray(PeqProfile.MAX_BANDS),
          targetA2 = DoubleArray(PeqProfile.MAX_BANDS),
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
  private var latestState: ParametricEqState = ParametricEqState()
  private var configuredSampleRateHz: Int = 0

  @Volatile
  var bitPerfectBypass: Boolean = false

  @Volatile
  var abTrueBypass: Boolean = false

  @Volatile
  private var activeSnapshot: PeqSnapshot = PeqSnapshot.BYPASS

  // Owned exclusively by audio render thread
  private var z1: DoubleArray = DoubleArray(0)
  private var z2: DoubleArray = DoubleArray(0)
  private var curB0: DoubleArray = DoubleArray(PeqProfile.MAX_BANDS) { 1.0 }
  private var curB1: DoubleArray = DoubleArray(PeqProfile.MAX_BANDS)
  private var curB2: DoubleArray = DoubleArray(PeqProfile.MAX_BANDS)
  private var curA1: DoubleArray = DoubleArray(PeqProfile.MAX_BANDS)
  private var curA2: DoubleArray = DoubleArray(PeqProfile.MAX_BANDS)
  private var curPreampLinear: Double = 1.0
  private var lastAppliedSnapshot: PeqSnapshot = PeqSnapshot.BYPASS
  private var rampSamplesRemaining: Int = 0
  private var rampBandCount: Int = 0
  private var wasBypassed: Boolean = true

  fun updateState(state: ParametricEqState) {
    val sanitized = state.sanitized()
    synchronized(coeffLock) {
      latestState = sanitized
      if (configuredSampleRateHz > 0) {
        activeSnapshot = buildSnapshot(sanitized, configuredSampleRateHz)
      }
    }
  }

  fun currentState(): ParametricEqState = synchronized(coeffLock) { latestState }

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

    if (bitPerfectBypass || !AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ) {
      z1 = DoubleArray(0)
      z2 = DoubleArray(0)
      wasBypassed = true
      return AudioProcessor.AudioFormat.NOT_SET
    }

    val stateSize = inputAudioFormat.channelCount * PeqProfile.MAX_BANDS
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
    lastAppliedSnapshot = PeqSnapshot.BYPASS
    rampSamplesRemaining = 0
    rampBandCount = 0
    synchronized(coeffLock) {
      configuredSampleRateHz = 0
      activeSnapshot = PeqSnapshot.BYPASS
    }
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining <= 0) return

    val snapshot = activeSnapshot
    val encoding = inputAudioFormat.encoding
    val channels = inputAudioFormat.channelCount
    if (abTrueBypass || !snapshot.enabled || snapshot.isUnity || !AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ) {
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
      rampBandCount = maxOf(lastAppliedSnapshot.bandCount, snapshot.bandCount).coerceIn(0, PeqProfile.MAX_BANDS)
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
        val activeRampBands = rampBandCount
        for (frame in 0 until rampFrames) {
          stepRampTowards(snapshot, activeRampBands)
          for (ch in 0 until channels) {
            val normalized = inputBuffer.getShort().toDouble() * INV_PCM_16_SCALE
            val processed = processRampingSample(normalized, ch, activeRampBands)
            val q =
              (processed * PCM_16_SCALE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            out.putShort(q)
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
                  ch * PeqProfile.MAX_BANDS,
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
              val q =
                (processed * PCM_16_SCALE)
                  .roundToInt()
                  .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                  .toShort()
              out.putShort(q)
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
        val activeRampBands = rampBandCount
        for (frame in 0 until rampFrames) {
          stepRampTowards(snapshot, activeRampBands)
          for (ch in 0 until channels) {
            val raw = inputBuffer.getFloat().toDouble()
            val processed = processRampingSample(raw, ch, activeRampBands)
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
              val raw = inputBuffer.getFloat().toDouble()
              val processed =
                processSteadySample(
                  raw,
                  ch * PeqProfile.MAX_BANDS,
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

  private fun stepRampTowards(
    snapshot: PeqSnapshot,
    activeRampBands: Int,
  ) {
    val rem = rampSamplesRemaining
    if (rem <= 0) return
    val alpha = 1.0 / rem.toDouble()
    curPreampLinear += (snapshot.preampLinear - curPreampLinear) * alpha
    val tb0 = snapshot.targetB0
    val tb1 = snapshot.targetB1
    val tb2 = snapshot.targetB2
    val ta1 = snapshot.targetA1
    val ta2 = snapshot.targetA2
    for (i in 0 until activeRampBands) {
      curB0[i] += (tb0[i] - curB0[i]) * alpha
      curB1[i] += (tb1[i] - curB1[i]) * alpha
      curB2[i] += (tb2[i] - curB2[i]) * alpha
      curA1[i] += (ta1[i] - curA1[i]) * alpha
      curA2[i] += (ta2[i] - curA2[i]) * alpha
    }
    rampSamplesRemaining = rem - 1
  }

  private fun processRampingSample(
    inputSample: Double,
    channelIndex: Int,
    activeRampBands: Int,
  ): Double {
    var x = inputSample * curPreampLinear
    val stateOffset = channelIndex * PeqProfile.MAX_BANDS
    for (b in 0 until activeRampBands) {
      val idx = stateOffset + b
      val y = curB0[b] * x + z1[idx]
      var nz1 = curB1[b] * x - curA1[b] * y + z2[idx]
      var nz2 = curB2[b] * x - curA2[b] * y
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

  private fun snapCurrentCoeffsTo(snapshot: PeqSnapshot) {
    lastAppliedSnapshot = snapshot
    rampSamplesRemaining = 0
    rampBandCount = snapshot.bandCount
    curPreampLinear = snapshot.preampLinear
    val tb0 = snapshot.targetB0
    val tb1 = snapshot.targetB1
    val tb2 = snapshot.targetB2
    val ta1 = snapshot.targetA1
    val ta2 = snapshot.targetA2
    for (i in 0 until PeqProfile.MAX_BANDS) {
      curB0[i] = tb0[i]
      curB1[i] = tb1[i]
      curB2[i] = tb2[i]
      curA1[i] = ta1[i]
      curA2[i] = ta2[i]
    }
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

  private fun buildSnapshot(
    state: ParametricEqState,
    sampleRateHz: Int,
  ): PeqSnapshot {
    if (!state.enabled) return PeqSnapshot.BYPASS
    val preampUnity = abs(state.preampDb) < BiquadFilter.MIN_ACTIVE_GAIN_DB
    val preampLinear = if (preampUnity) 1.0 else 10.0.pow(state.preampDb.toDouble() / 20.0)

    val bandCount = state.bands.size.coerceAtMost(PeqProfile.MAX_BANDS)
    val tb0 = DoubleArray(PeqProfile.MAX_BANDS) { 1.0 }
    val tb1 = DoubleArray(PeqProfile.MAX_BANDS)
    val tb2 = DoubleArray(PeqProfile.MAX_BANDS)
    val ta1 = DoubleArray(PeqProfile.MAX_BANDS)
    val ta2 = DoubleArray(PeqProfile.MAX_BANDS)
    var activeCount = 0
    val tempIdx = IntArray(bandCount)

    for (idx in 0 until bandCount) {
      val band = state.bands[idx]
      if (!band.enabled) continue
      val c: BiquadCoefficients =
        BiquadFilter.design(
          type = band.type,
          sampleRateHz = sampleRateHz,
          centerFreqHz = band.frequencyHz,
          gainDb = band.gainDb,
          q = band.q,
          maxGainDb = PeqBand.MAX_GAIN_DB,
        )
      if (!c.isBypassed) {
        tempIdx[activeCount++] = idx
        tb0[idx] = c.b0
        tb1[idx] = c.b1
        tb2[idx] = c.b2
        ta1[idx] = c.a1
        ta2[idx] = c.a2
      }
    }

    val activeIndices = tempIdx.copyOf(activeCount)
    val activeB0 = DoubleArray(activeCount) { tb0[activeIndices[it]] }
    val activeB1 = DoubleArray(activeCount) { tb1[activeIndices[it]] }
    val activeB2 = DoubleArray(activeCount) { tb2[activeIndices[it]] }
    val activeA1 = DoubleArray(activeCount) { ta1[activeIndices[it]] }
    val activeA2 = DoubleArray(activeCount) { ta2[activeIndices[it]] }

    return PeqSnapshot(
      enabled = true,
      preampLinear = preampLinear,
      bandCount = bandCount,
      targetB0 = tb0,
      targetB1 = tb1,
      targetB2 = tb2,
      targetA1 = ta1,
      targetA2 = ta2,
      activeCount = activeCount,
      activeIndices = activeIndices,
      activeB0 = activeB0,
      activeB1 = activeB1,
      activeB2 = activeB2,
      activeA1 = activeA1,
      activeA2 = activeA2,
      isUnity = preampUnity && activeCount == 0,
    )
  }

  companion object {
    private const val RAMP_MS = 10
    private const val PCM_16_SCALE = 32768.0
    private const val INV_PCM_16_SCALE = 1.0 / PCM_16_SCALE
  }
}
