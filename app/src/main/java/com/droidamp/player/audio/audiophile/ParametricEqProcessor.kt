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
  private class BandCoeffs(
    val active: Boolean,
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
  ) {
    companion object {
      val UNITY = BandCoeffs(false, 1.0, 0.0, 0.0, 0.0, 0.0)
    }
  }

  private class PeqSnapshot(
    val enabled: Boolean,
    val preampLinear: Double,
    val bands: Array<BandCoeffs>,
    val isUnity: Boolean,
  ) {
    companion object {
      val BYPASS = PeqSnapshot(false, 1.0, emptyArray(), true)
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
      lastAppliedSnapshot = snapshot
      rampSamplesRemaining = ((configuredSampleRateHz * RAMP_MS) / 1000).coerceAtLeast(1)
    }

    when (encoding) {
      C.ENCODING_PCM_16BIT -> {
        val bytesPerFrame = channels * 2
        val frameCount = remaining / bytesPerFrame
        if (frameCount <= 0) return
        val out = replaceOutputBuffer(frameCount * bytesPerFrame)
        for (frame in 0 until frameCount) {
          stepRampTowards(snapshot)
          for (ch in 0 until channels) {
            val normalized = inputBuffer.getShort().toDouble() * INV_PCM_16_SCALE
            val processed = processSample(normalized, ch, snapshot.bands.size, snapshot)
            val q =
              (processed * PCM_16_SCALE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            out.putShort(q)
          }
        }
        out.flip()
      }
      C.ENCODING_PCM_FLOAT -> {
        val bytesPerFrame = channels * 4
        val frameCount = remaining / bytesPerFrame
        if (frameCount <= 0) return
        val out = replaceOutputBuffer(frameCount * bytesPerFrame)
        for (frame in 0 until frameCount) {
          stepRampTowards(snapshot)
          for (ch in 0 until channels) {
            val raw = inputBuffer.getFloat().toDouble()
            val processed = processSample(raw, ch, snapshot.bands.size, snapshot)
            out.putFloat(processed.toFloat())
          }
        }
        out.flip()
      }
    }
  }

  private fun stepRampTowards(snapshot: PeqSnapshot) {
    val rem = rampSamplesRemaining
    if (rem <= 0) return
    val alpha = 1.0 / rem.toDouble()
    curPreampLinear += (snapshot.preampLinear - curPreampLinear) * alpha
    for (i in 0 until PeqProfile.MAX_BANDS) {
      val target = snapshot.bands.getOrNull(i) ?: BandCoeffs.UNITY
      curB0[i] += (target.b0 - curB0[i]) * alpha
      curB1[i] += (target.b1 - curB1[i]) * alpha
      curB2[i] += (target.b2 - curB2[i]) * alpha
      curA1[i] += (target.a1 - curA1[i]) * alpha
      curA2[i] += (target.a2 - curA2[i]) * alpha
    }
    rampSamplesRemaining = rem - 1
  }

  private fun processSample(
    inputSample: Double,
    channelIndex: Int,
    bandCount: Int,
    snapshot: PeqSnapshot,
  ): Double {
    var x = inputSample * curPreampLinear
    val stateOffset = channelIndex * PeqProfile.MAX_BANDS
    val isRamping = rampSamplesRemaining > 0

    for (b in 0 until bandCount) {
      val target = snapshot.bands[b]
      if (!target.active && !isRamping) continue
      val idx = stateOffset + b
      val b0 = if (isRamping) curB0[b] else target.b0
      val b1 = if (isRamping) curB1[b] else target.b1
      val b2 = if (isRamping) curB2[b] else target.b2
      val a1 = if (isRamping) curA1[b] else target.a1
      val a2 = if (isRamping) curA2[b] else target.a2

      val y = b0 * x + z1[idx]
      var nz1 = b1 * x - a1 * y + z2[idx]
      var nz2 = b2 * x - a2 * y
      if (abs(nz1) < BiquadFilter.DENORMAL_THRESHOLD) nz1 = 0.0
      if (abs(nz2) < BiquadFilter.DENORMAL_THRESHOLD) nz2 = 0.0
      z1[idx] = nz1
      z2[idx] = nz2
      x = y
    }
    return x
  }

  private fun snapCurrentCoeffsTo(snapshot: PeqSnapshot) {
    lastAppliedSnapshot = snapshot
    rampSamplesRemaining = 0
    curPreampLinear = snapshot.preampLinear
    for (i in 0 until PeqProfile.MAX_BANDS) {
      val b = snapshot.bands.getOrNull(i) ?: BandCoeffs.UNITY
      curB0[i] = b.b0
      curB1[i] = b.b1
      curB2[i] = b.b2
      curA1[i] = b.a1
      curA2[i] = b.a2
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

    var anyBandActive = false
    val coeffBands =
      Array(state.bands.size.coerceAtMost(PeqProfile.MAX_BANDS)) { idx ->
        val band = state.bands[idx]
        if (!band.enabled) {
          BandCoeffs.UNITY
        } else {
          val c: BiquadCoefficients =
            BiquadFilter.design(
              type = band.type,
              sampleRateHz = sampleRateHz,
              centerFreqHz = band.frequencyHz,
              gainDb = band.gainDb,
              q = band.q,
              maxGainDb = PeqBand.MAX_GAIN_DB,
            )
          if (c.isBypassed) {
            BandCoeffs.UNITY
          } else {
            anyBandActive = true
            BandCoeffs(true, c.b0, c.b1, c.b2, c.a1, c.a2)
          }
        }
      }

    return PeqSnapshot(
      enabled = true,
      preampLinear = preampLinear,
      bands = coeffBands,
      isUnity = preampUnity && !anyBandActive,
    )
  }

  companion object {
    private const val RAMP_MS = 10
    private const val PCM_16_SCALE = 32768.0
    private const val INV_PCM_16_SCALE = 1.0 / PCM_16_SCALE
  }
}
