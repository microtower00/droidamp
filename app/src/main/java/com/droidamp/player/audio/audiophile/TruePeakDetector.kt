package com.droidamp.player.audio.audiophile

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

data class TruePeakSnapshot(
  val leftRmsDb: Float = FLOOR_DB,
  val rightRmsDb: Float = FLOOR_DB,
  val leftTruePeakDbtp: Float = FLOOR_DB,
  val rightTruePeakDbtp: Float = FLOOR_DB,
  val leftPeakHoldDbtp: Float = FLOOR_DB,
  val rightPeakHoldDbtp: Float = FLOOR_DB,
  val clippedSticky: Boolean = false,
) {
  companion object {
    const val FLOOR_DB = -60f
    val SILENT = TruePeakSnapshot()
  }
}

/**
 * Pure-Kotlin 4x oversampled polyphase FIR true-peak (ITU-R BS.1770-4 style) & L/R RMS meter.
 *
 * Uses a preallocated 12-tap-per-phase history buffer (zero allocations on audio render thread)
 * to catch inter-sample overs (> 0.0 dBTP) and drive VU meters + sticky CLIP LED.
 */
class TruePeakDetector {
  private val meterLock = Any()
  private val history = FloatArray(MAX_CHANNELS * TAPS_PER_PHASE)
  private var historyWritePos = 0
  private val resetHistoryPending = AtomicBoolean(false)
  private var sampleRateHz = DEFAULT_SAMPLE_RATE_HZ

  private var leftRmsDb = TruePeakSnapshot.FLOOR_DB
  private var rightRmsDb = TruePeakSnapshot.FLOOR_DB
  private var leftTpDb = TruePeakSnapshot.FLOOR_DB
  private var rightTpDb = TruePeakSnapshot.FLOOR_DB
  private var leftHoldDb = TruePeakSnapshot.FLOOR_DB
  private var rightHoldDb = TruePeakSnapshot.FLOOR_DB
  private var leftHoldTicks = 0
  private var rightHoldTicks = 0
  private var sessionMaxTruePeakLinear = 0f

  private val stickyClipped = AtomicBoolean(false)

  @Volatile
  var fullPrecisionMeteringEnabled: Boolean = true

  fun configure(sampleRateHz: Int) {
    history.fill(0f)
    historyWritePos = 0
    resetHistoryPending.set(false)
    synchronized(meterLock) {
      this.sampleRateHz = sampleRateHz.coerceAtLeast(8_000)
      resetMetersLocked()
    }
  }

  fun clearClipLatch() {
    stickyClipped.set(false)
  }

  fun isClippedSticky(): Boolean = stickyClipped.get()

  fun resetAll() {
    stickyClipped.set(false)
    resetHistoryPending.set(true)
    synchronized(meterLock) {
      resetMetersLocked()
    }
  }

  fun resetMetersPreservingClip() {
    resetHistoryPending.set(true)
    synchronized(meterLock) {
      resetMetersLocked()
    }
  }

  fun processInterleavedFloat(
    buffer: ByteBuffer,
    startOffset: Int,
    byteCount: Int,
    channelCount: Int,
  ) {
    if (channelCount <= 0 || byteCount <= 0) return
    val bytesPerFrame = channelCount * 4
    val frameCount = byteCount / bytesPerFrame
    if (frameCount <= 0) return
    consumePendingHistoryReset()

    var localLeftSumSq = 0.0
    var localRightSumSq = 0.0
    var maxLeftPeak = 0f
    var maxRightPeak = 0f

    if (!fullPrecisionMeteringEnabled) {
      var pos = startOffset
      for (f in 0 until frameCount) {
        val l = buffer.getFloat(pos)
        val r = if (channelCount >= 2) buffer.getFloat(pos + 4) else l
        pos += bytesPerFrame
        localLeftSumSq += l.toDouble() * l.toDouble()
        localRightSumSq += r.toDouble() * r.toDouble()
        val al = abs(l)
        val ar = abs(r)
        if (al > maxLeftPeak) maxLeftPeak = al
        if (ar > maxRightPeak) maxRightPeak = ar
      }
      if (maxOf(maxLeftPeak, maxRightPeak, historyMaxAbs()) < FAST_PATH_CLIP_SAFE_LIMIT) {
        val tailFrames = minOf(frameCount, TAPS_PER_PHASE)
        var tailPos = startOffset + (frameCount - tailFrames) * bytesPerFrame
        for (i in 0 until tailFrames) {
          val l = buffer.getFloat(tailPos)
          val r = if (channelCount >= 2) buffer.getFloat(tailPos + 4) else l
          tailPos += bytesPerFrame
          pushHistoryFrame(l, r)
        }
        commitChunkMeters(localLeftSumSq, localRightSumSq, frameCount, maxLeftPeak, maxRightPeak)
        return
      }
    }

    localLeftSumSq = 0.0
    localRightSumSq = 0.0
    maxLeftPeak = 0f
    maxRightPeak = 0f
    var clippedInChunk = false
    var wp = historyWritePos
    var pos = startOffset
    for (f in 0 until frameCount) {
      val l = buffer.getFloat(pos)
      val r = if (channelCount >= 2) buffer.getFloat(pos + 4) else l
      pos += bytesPerFrame

      history[wp] = l
      history[TAPS_PER_PHASE + wp] = r
      val lPeak = evaluateChannel4xTruePeak(channelOffset = 0, latestIndex = wp)
      val rPeak = evaluateChannel4xTruePeak(channelOffset = TAPS_PER_PHASE, latestIndex = wp)
      if (lPeak > maxLeftPeak) maxLeftPeak = lPeak
      if (rPeak > maxRightPeak) maxRightPeak = rPeak
      if (lPeak > 1.0f || rPeak > 1.0f) clippedInChunk = true
      localLeftSumSq += l.toDouble() * l.toDouble()
      localRightSumSq += r.toDouble() * r.toDouble()
      wp++
      if (wp >= TAPS_PER_PHASE) wp = 0
    }
    historyWritePos = wp
    if (clippedInChunk) stickyClipped.set(true)
    commitChunkMeters(localLeftSumSq, localRightSumSq, frameCount, maxLeftPeak, maxRightPeak)
  }

  fun processInterleavedPcm16(
    buffer: ByteBuffer,
    startOffset: Int,
    byteCount: Int,
    channelCount: Int,
  ) {
    if (channelCount <= 0 || byteCount <= 0) return
    val bytesPerFrame = channelCount * 2
    val frameCount = byteCount / bytesPerFrame
    if (frameCount <= 0) return
    consumePendingHistoryReset()

    var localLeftSumSq = 0.0
    var localRightSumSq = 0.0
    var maxLeftPeak = 0f
    var maxRightPeak = 0f

    if (!fullPrecisionMeteringEnabled) {
      var pos = startOffset
      for (f in 0 until frameCount) {
        val l = buffer.getShort(pos).toFloat() * INV_PCM16
        val r = if (channelCount >= 2) buffer.getShort(pos + 2).toFloat() * INV_PCM16 else l
        pos += bytesPerFrame
        localLeftSumSq += l.toDouble() * l.toDouble()
        localRightSumSq += r.toDouble() * r.toDouble()
        val al = abs(l)
        val ar = abs(r)
        if (al > maxLeftPeak) maxLeftPeak = al
        if (ar > maxRightPeak) maxRightPeak = ar
      }
      if (maxOf(maxLeftPeak, maxRightPeak, historyMaxAbs()) < FAST_PATH_CLIP_SAFE_LIMIT) {
        val tailFrames = minOf(frameCount, TAPS_PER_PHASE)
        var tailPos = startOffset + (frameCount - tailFrames) * bytesPerFrame
        for (i in 0 until tailFrames) {
          val l = buffer.getShort(tailPos).toFloat() * INV_PCM16
          val r = if (channelCount >= 2) buffer.getShort(tailPos + 2).toFloat() * INV_PCM16 else l
          tailPos += bytesPerFrame
          pushHistoryFrame(l, r)
        }
        commitChunkMeters(localLeftSumSq, localRightSumSq, frameCount, maxLeftPeak, maxRightPeak)
        return
      }
    }

    localLeftSumSq = 0.0
    localRightSumSq = 0.0
    maxLeftPeak = 0f
    maxRightPeak = 0f
    var clippedInChunk = false
    var wp = historyWritePos
    var pos = startOffset
    for (f in 0 until frameCount) {
      val l = buffer.getShort(pos).toFloat() * INV_PCM16
      val r = if (channelCount >= 2) buffer.getShort(pos + 2).toFloat() * INV_PCM16 else l
      pos += bytesPerFrame

      history[wp] = l
      history[TAPS_PER_PHASE + wp] = r
      val lPeak = evaluateChannel4xTruePeak(channelOffset = 0, latestIndex = wp)
      val rPeak = evaluateChannel4xTruePeak(channelOffset = TAPS_PER_PHASE, latestIndex = wp)
      if (lPeak > maxLeftPeak) maxLeftPeak = lPeak
      if (rPeak > maxRightPeak) maxRightPeak = rPeak
      if (lPeak > 1.0f || rPeak > 1.0f) clippedInChunk = true
      localLeftSumSq += l.toDouble() * l.toDouble()
      localRightSumSq += r.toDouble() * r.toDouble()
      wp++
      if (wp >= TAPS_PER_PHASE) wp = 0
    }
    historyWritePos = wp
    if (clippedInChunk) stickyClipped.set(true)
    commitChunkMeters(localLeftSumSq, localRightSumSq, frameCount, maxLeftPeak, maxRightPeak)
  }

  fun processStereoArrays(
    leftSamples: FloatArray,
    rightSamples: FloatArray,
    frameCount: Int = minOf(leftSamples.size, rightSamples.size),
  ) {
    if (frameCount <= 0) return
    consumePendingHistoryReset()

    var localLeftSumSq = 0.0
    var localRightSumSq = 0.0
    var maxLeftPeak = 0f
    var maxRightPeak = 0f
    var clippedInChunk = false
    var wp = historyWritePos
    for (i in 0 until frameCount) {
      val l = leftSamples[i]
      val r = rightSamples[i]
      history[wp] = l
      history[TAPS_PER_PHASE + wp] = r
      val lPeak = evaluateChannel4xTruePeak(channelOffset = 0, latestIndex = wp)
      val rPeak = evaluateChannel4xTruePeak(channelOffset = TAPS_PER_PHASE, latestIndex = wp)
      if (lPeak > maxLeftPeak) maxLeftPeak = lPeak
      if (rPeak > maxRightPeak) maxRightPeak = rPeak
      if (lPeak > 1.0f || rPeak > 1.0f) clippedInChunk = true
      localLeftSumSq += l.toDouble() * l.toDouble()
      localRightSumSq += r.toDouble() * r.toDouble()
      wp++
      if (wp >= TAPS_PER_PHASE) wp = 0
    }
    historyWritePos = wp
    if (clippedInChunk) stickyClipped.set(true)
    commitChunkMeters(localLeftSumSq, localRightSumSq, frameCount, maxLeftPeak, maxRightPeak)
  }

  fun processInterleavedFloatArray(
    samples: FloatArray,
    frameCount: Int,
    channelCount: Int,
  ) {
    if (channelCount <= 0 || frameCount <= 0) return
    val safeFrames = minOf(frameCount, samples.size / channelCount)
    if (safeFrames <= 0) return
    consumePendingHistoryReset()

    var localLeftSumSq = 0.0
    var localRightSumSq = 0.0
    var maxLeftPeak = 0f
    var maxRightPeak = 0f
    var clippedInChunk = false
    var wp = historyWritePos
    var pos = 0
    for (f in 0 until safeFrames) {
      val l = samples[pos]
      val r =
        when {
          channelCount == 1 -> l
          channelCount == 2 -> samples[pos + 1]
          else -> {
            var peakOther = samples[pos + 1]
            for (ch in 2 until channelCount) {
              if (abs(samples[pos + ch]) > abs(peakOther)) {
                peakOther = samples[pos + ch]
              }
            }
            peakOther
          }
        }
      pos += channelCount

      history[wp] = l
      history[TAPS_PER_PHASE + wp] = r
      val lPeak = evaluateChannel4xTruePeak(channelOffset = 0, latestIndex = wp)
      val rPeak = evaluateChannel4xTruePeak(channelOffset = TAPS_PER_PHASE, latestIndex = wp)
      if (lPeak > maxLeftPeak) maxLeftPeak = lPeak
      if (rPeak > maxRightPeak) maxRightPeak = rPeak
      if (lPeak > 1.0f || rPeak > 1.0f) clippedInChunk = true
      localLeftSumSq += l.toDouble() * l.toDouble()
      localRightSumSq += r.toDouble() * r.toDouble()
      wp++
      if (wp >= TAPS_PER_PHASE) wp = 0
    }
    historyWritePos = wp
    if (clippedInChunk) stickyClipped.set(true)
    commitChunkMeters(localLeftSumSq, localRightSumSq, safeFrames, maxLeftPeak, maxRightPeak)
  }

  fun maxObservedTruePeakLinear(): Float = synchronized(meterLock) { sessionMaxTruePeakLinear }

  fun readSnapshot(isPlaying: Boolean): TruePeakSnapshot =
    synchronized(meterLock) {
      val clipped = stickyClipped.get()
      if (!isPlaying) {
        leftRmsDb = (leftRmsDb - PAUSED_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
        rightRmsDb = (rightRmsDb - PAUSED_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
        leftTpDb = (leftTpDb - PAUSED_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
        rightTpDb = (rightTpDb - PAUSED_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
        leftHoldDb = (leftHoldDb - PAUSED_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
        rightHoldDb = (rightHoldDb - PAUSED_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
        leftHoldTicks = 0
        rightHoldTicks = 0
        return TruePeakSnapshot(
          leftRmsDb = leftRmsDb,
          rightRmsDb = rightRmsDb,
          leftTruePeakDbtp = leftTpDb,
          rightTruePeakDbtp = rightTpDb,
          leftPeakHoldDbtp = leftHoldDb,
          rightPeakHoldDbtp = rightHoldDb,
          clippedSticky = clipped,
        )
      }

      val outLeftRms = leftRmsDb
      val outRightRms = rightRmsDb
      val outLeftTp = leftTpDb
      val outRightTp = rightTpDb
      val outLeftHold = leftHoldDb
      val outRightHold = rightHoldDb

      // Smooth VU decay for subsequent ~60fps UI ticks if no new audio buffer arrives
      leftRmsDb = (leftRmsDb - ACTIVE_VU_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
      rightRmsDb = (rightRmsDb - ACTIVE_VU_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
      leftTpDb = (leftTpDb - ACTIVE_VU_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)
      rightTpDb = (rightTpDb - ACTIVE_VU_DECAY_DB).coerceAtLeast(TruePeakSnapshot.FLOOR_DB)

      if (leftHoldTicks > 0) {
        leftHoldTicks--
      } else {
        leftHoldDb = (leftHoldDb - HOLD_DECAY_DB_PER_TICK).coerceAtLeast(leftTpDb)
      }
      if (rightHoldTicks > 0) {
        rightHoldTicks--
      } else {
        rightHoldDb = (rightHoldDb - HOLD_DECAY_DB_PER_TICK).coerceAtLeast(rightTpDb)
      }

      TruePeakSnapshot(
        leftRmsDb = outLeftRms,
        rightRmsDb = outRightRms,
        leftTruePeakDbtp = outLeftTp,
        rightTruePeakDbtp = outRightTp,
        leftPeakHoldDbtp = outLeftHold,
        rightPeakHoldDbtp = outRightHold,
        clippedSticky = clipped,
      )
    }

  private fun consumePendingHistoryReset() {
    if (resetHistoryPending.compareAndSet(true, false)) {
      history.fill(0f)
      historyWritePos = 0
    }
  }

  private fun historyMaxAbs(): Float {
    var m = 0f
    val h = history
    for (i in h.indices) {
      val a = abs(h[i])
      if (a > m) m = a
    }
    return m
  }

  private fun pushHistoryFrame(
    l: Float,
    r: Float,
  ) {
    val wp = historyWritePos
    history[wp] = l
    history[TAPS_PER_PHASE + wp] = r
    var next = wp + 1
    if (next >= TAPS_PER_PHASE) next = 0
    historyWritePos = next
  }

  private fun evaluateChannel4xTruePeak(
    channelOffset: Int,
    latestIndex: Int,
  ): Float {
    // Phase 0 = direct sample aligned at tap 5 (no interpolation loss on native samples)
    var centerIdx = latestIndex - CENTER_TAP
    if (centerIdx < 0) centerIdx += TAPS_PER_PHASE
    var maxPeak = abs(history[channelOffset + centerIdx])

    for (phase in 1..3) {
      val coeffs = POLYPHASE_COEFFS[phase]
      var acc = 0f
      var tapIdx = latestIndex
      for (t in 0 until TAPS_PER_PHASE) {
        acc += history[channelOffset + tapIdx] * coeffs[t]
        tapIdx--
        if (tapIdx < 0) tapIdx = TAPS_PER_PHASE - 1
      }
      val a = abs(acc)
      if (a > maxPeak) maxPeak = a
    }
    return maxPeak
  }

  private fun commitChunkMeters(
    leftSumSq: Double,
    rightSumSq: Double,
    frameCount: Int,
    leftPeak: Float,
    rightPeak: Float,
  ) {
    val n = frameCount.coerceAtLeast(1)
    val lRmsLinear = sqrt(leftSumSq / n).toFloat()
    val rRmsLinear = sqrt(rightSumSq / n).toFloat()
    val newLRmsDb = linearToDb(lRmsLinear)
    val newRRmsDb = linearToDb(rRmsLinear)
    val newLTpDb = linearToDb(leftPeak)
    val newRTpDb = linearToDb(rightPeak)

    synchronized(meterLock) {
      val framePeak = maxOf(leftPeak, rightPeak)
      if (framePeak > sessionMaxTruePeakLinear) {
        sessionMaxTruePeakLinear = framePeak
      }
      if (newLRmsDb > leftRmsDb) leftRmsDb = newLRmsDb
      if (newRRmsDb > rightRmsDb) rightRmsDb = newRRmsDb
      if (newLTpDb > leftTpDb) leftTpDb = newLTpDb
      if (newRTpDb > rightTpDb) rightTpDb = newRTpDb

      if (newLTpDb >= leftHoldDb) {
        leftHoldDb = newLTpDb
        leftHoldTicks = PEAK_HOLD_TICKS
      }
      if (newRTpDb >= rightHoldDb) {
        rightHoldDb = newRTpDb
        rightHoldTicks = PEAK_HOLD_TICKS
      }
    }
  }

  private fun linearToDb(linear: Float): Float {
    if (linear <= 1e-6f) return TruePeakSnapshot.FLOOR_DB
    return (20f * log10(linear)).coerceIn(TruePeakSnapshot.FLOOR_DB, MAX_DBTP)
  }

  private fun resetMetersLocked() {
    leftRmsDb = TruePeakSnapshot.FLOOR_DB
    rightRmsDb = TruePeakSnapshot.FLOOR_DB
    leftTpDb = TruePeakSnapshot.FLOOR_DB
    rightTpDb = TruePeakSnapshot.FLOOR_DB
    leftHoldDb = TruePeakSnapshot.FLOOR_DB
    rightHoldDb = TruePeakSnapshot.FLOOR_DB
    leftHoldTicks = 0
    rightHoldTicks = 0
    sessionMaxTruePeakLinear = 0f
  }

  companion object {
    const val DEFAULT_SAMPLE_RATE_HZ = 44_100
    private const val TAPS_PER_PHASE = 12
    private const val CENTER_TAP = 5
    private const val MAX_CHANNELS = 2
    private const val INV_PCM16 = 1.0f / 32768.0f
    private const val MAX_DBTP = 12.0f
    private const val ACTIVE_VU_DECAY_DB = 0.8f
    private const val PAUSED_DECAY_DB = 3.5f
    private const val HOLD_DECAY_DB_PER_TICK = 0.35f
    private const val PEAK_HOLD_TICKS = 90 // ~1.5 s at ~60 Hz UI cadence

    /**
     * 4x polyphase FIR interpolation kernels (48 taps split into 4 x 12-tap phases),
     * Kaiser/Blackman-Harris windowed sinc normalized per phase for exact 0 dB DC unity gain.
     */
    private val POLYPHASE_COEFFS: Array<FloatArray> = buildPolyphaseCoefficients()
    private val FAST_PATH_CLIP_SAFE_LIMIT: Float = computeClipSafeLimit(POLYPHASE_COEFFS)

    private fun computeClipSafeLimit(coeffs: Array<FloatArray>): Float {
      var maxL1 = 1.0
      for (phase in 1 until coeffs.size) {
        var sumAbs = 0.0
        val row = coeffs[phase]
        for (t in row.indices) {
          sumAbs += abs(row[t].toDouble())
        }
        if (sumAbs > maxL1) maxL1 = sumAbs
      }
      return (0.995 / maxL1).toFloat()
    }

    private fun buildPolyphaseCoefficients(): Array<FloatArray> {
      val totalTaps = TAPS_PER_PHASE * 4
      val kernel = Array(4) { FloatArray(TAPS_PER_PHASE) }
      // Phase 0 maps directly onto center tap without attenuation
      kernel[0][CENTER_TAP] = 1.0f

      for (phase in 1..3) {
        val frac = phase * 0.25
        var sum = 0.0
        for (tap in 0 until TAPS_PER_PHASE) {
          val delta = (tap - CENTER_TAP) - frac
          val sinc =
            if (abs(delta) < 1e-9) {
              1.0
            } else {
              sin(PI * delta) / (PI * delta)
            }
          val w =
            if (abs(delta) >= 6.0) {
              0.0
            } else {
              0.5 * (1.0 + cos(PI * delta / 6.0))
            }
          val c = sinc * w
          kernel[phase][tap] = c.toFloat()
          sum += c
        }
        val invSum = (1.0 / sum).toFloat()
        for (tap in 0 until TAPS_PER_PHASE) {
          kernel[phase][tap] *= invSum
        }
      }
      require(totalTaps == 48)
      return kernel
    }
  }
}
