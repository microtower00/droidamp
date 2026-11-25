package com.droidamp.player.audio.audiophile

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Pure-Kotlin ITU-R BS.1770-4 / EBU R128 loudness and ReplayGain 2.0 analyzer.
 *
 * Implements two-stage K-weighting (1682 Hz +4 dB high shelf + 38.1 Hz RLB high-pass),
 * 400 ms sliding gating blocks with 75% overlap (100 ms steps), -70 LUFS absolute gate,
 * -10 LU relative gate, and 4x oversampled True-Peak measurement via [TruePeakDetector].
 *
 * ReplayGain 2.0 calibration uses -18.0 LUFS target reference:
 * `replayGainDb = -18.0 - integratedLufs`.
 */
object EbuR128Analyzer {

  const val REPLAYGAIN_2_TARGET_LUFS = -18.0
  const val BS1770_CHANNEL_OFFSET_LUFS = -0.691
  const val BLOCK_DURATION_SEC = 0.4
  const val HOP_DURATION_SEC = 0.1
  const val SUB_BLOCKS_PER_GATING_BLOCK = 4
  const val ABSOLUTE_GATE_LUFS = -70.0
  const val RELATIVE_GATE_OFFSET_LU = -10.0

  data class LoudnessResult(
    val integratedLufs: Double,
    val replayGainDb: Float,
    val truePeakLinear: Float,
    val truePeakDb: Float,
    val sampleRateHz: Int,
    val totalFrames: Long,
    val subBlockEnergies: DoubleArray,
  ) {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is LoudnessResult) return false
      return integratedLufs == other.integratedLufs &&
        replayGainDb == other.replayGainDb &&
        truePeakLinear == other.truePeakLinear &&
        truePeakDb == other.truePeakDb &&
        sampleRateHz == other.sampleRateHz &&
        totalFrames == other.totalFrames &&
        subBlockEnergies.contentEquals(other.subBlockEnergies)
    }

    override fun hashCode(): Int {
      var result = integratedLufs.hashCode()
      result = 31 * result + replayGainDb.hashCode()
      result = 31 * result + truePeakLinear.hashCode()
      result = 31 * result + truePeakDb.hashCode()
      result = 31 * result + sampleRateHz
      result = 31 * result + totalFrames.hashCode()
      result = 31 * result + subBlockEnergies.contentHashCode()
      return result
    }
  }

  data class AlbumLoudnessResult(
    val integratedLufs: Double,
    val albumGainDb: Float,
    val albumTruePeakLinear: Float,
  )

  fun analyzePcmFloat(
    interleavedSamples: FloatArray,
    frameCount: Int,
    sampleRateHz: Int,
    channelCount: Int,
  ): LoudnessResult? {
    val session = EbuR128Session(sampleRateHz, channelCount)
    session.processPcmFloat(interleavedSamples, frameCount)
    return session.finish()
  }

  fun computeAlbumLoudness(trackResults: List<LoudnessResult>): AlbumLoudnessResult? {
    if (trackResults.isEmpty()) return null
    var totalBlocks = 0
    var maxPeak = 0f
    for (result in trackResults) {
      maxPeak = max(maxPeak, result.truePeakLinear)
      val subCount = result.subBlockEnergies.size
      if (subCount >= SUB_BLOCKS_PER_GATING_BLOCK) {
        totalBlocks += subCount - SUB_BLOCKS_PER_GATING_BLOCK + 1
      }
    }
    if (totalBlocks == 0) return null
    val pooledBlocks = DoubleArray(totalBlocks)
    var outIdx = 0
    for (result in trackResults) {
      val subs = result.subBlockEnergies
      if (subs.size < SUB_BLOCKS_PER_GATING_BLOCK) continue
      for (i in 0..(subs.size - SUB_BLOCKS_PER_GATING_BLOCK)) {
        pooledBlocks[outIdx++] =
          (subs[i] + subs[i + 1] + subs[i + 2] + subs[i + 3]) / SUB_BLOCKS_PER_GATING_BLOCK
      }
    }
    val lufs = computeGatedLufsFromBlocks(pooledBlocks, outIdx) ?: return null
    return AlbumLoudnessResult(
      integratedLufs = lufs,
      albumGainDb = (REPLAYGAIN_2_TARGET_LUFS - lufs).toFloat(),
      albumTruePeakLinear = maxPeak,
    )
  }

  internal fun computeGatedLufsFromBlocks(
    blockPowers: DoubleArray,
    count: Int = blockPowers.size,
  ): Double? {
    if (count <= 0) return null
    val absThresholdPower = 10.0.pow((ABSOLUTE_GATE_LUFS - BS1770_CHANNEL_OFFSET_LUFS) / 10.0)

    var firstSum = 0.0
    var firstCount = 0
    for (i in 0 until count) {
      val power = blockPowers[i]
      if (power > absThresholdPower) {
        firstSum += power
        firstCount++
      }
    }
    if (firstCount == 0) return null

    val ungatedMeanPower = firstSum / firstCount
    val ungatedLufs = BS1770_CHANNEL_OFFSET_LUFS + 10.0 * log10(ungatedMeanPower)
    val relThresholdPower = 10.0.pow(((ungatedLufs + RELATIVE_GATE_OFFSET_LU) - BS1770_CHANNEL_OFFSET_LUFS) / 10.0)

    var secondSum = 0.0
    var secondCount = 0
    for (i in 0 until count) {
      val power = blockPowers[i]
      if (power > absThresholdPower && power > relThresholdPower) {
        secondSum += power
        secondCount++
      }
    }
    if (secondCount == 0) return null

    val gatedMeanPower = secondSum / secondCount
    return if (gatedMeanPower > 0.0) {
      BS1770_CHANNEL_OFFSET_LUFS + 10.0 * log10(gatedMeanPower)
    } else {
      null
    }
  }

  internal fun channelWeight(channelIndex: Int, channelCount: Int): Double {
    return when {
      channelCount <= 3 -> 1.0
      channelIndex == 3 -> 0.0 // LFE excluded per BS.1770-4
      channelIndex == 4 || channelIndex == 5 -> 1.4125375446227544 // +1.5 dB surrounds
      else -> 1.0
    }
  }
}

class EbuR128Session(
  val sampleRateHz: Int,
  val channelCount: Int,
) {
  init {
    require(sampleRateHz > 0) { "sampleRateHz must be positive: $sampleRateHz" }
    require(channelCount > 0) { "channelCount must be positive: $channelCount" }
  }

  private val kStage1 = createStage1ShelfCoeffs(sampleRateHz)
  private val kStage2 = createStage2RlbCoeffs(sampleRateHz)

  private val s1Z1 = DoubleArray(channelCount)
  private val s1Z2 = DoubleArray(channelCount)
  private val s2Z1 = DoubleArray(channelCount)
  private val s2Z2 = DoubleArray(channelCount)
  private val weights = DoubleArray(channelCount) { EbuR128Analyzer.channelWeight(it, channelCount) }

  private val hopFrames = (sampleRateHz * EbuR128Analyzer.HOP_DURATION_SEC).roundToInt().coerceAtLeast(1)
  private var hopAccumEnergy = 0.0
  private var hopFramePos = 0
  private var subBlockEnergies = DoubleArray(4096)
  private var subBlockCount = 0
  private var pcm16FloatScratch = FloatArray(0)

  private val truePeakDetector = TruePeakDetector()
  private var totalFrames = 0L

  private fun appendSubBlockEnergy(energy: Double) {
    if (subBlockCount >= subBlockEnergies.size) {
      subBlockEnergies = subBlockEnergies.copyOf(subBlockEnergies.size * 2)
    }
    subBlockEnergies[subBlockCount++] = energy
  }

  fun processPcmFloat(samples: FloatArray, frameCount: Int) {
    val maxFrames = minOf(frameCount, samples.size / channelCount)
    if (maxFrames <= 0) return
    truePeakDetector.processInterleavedFloatArray(samples, maxFrames, channelCount)
    val s1b0 = kStage1.b0
    val s1b1 = kStage1.b1
    val s1b2 = kStage1.b2
    val s1a1 = kStage1.a1
    val s1a2 = kStage1.a2
    val s2b0 = kStage2.b0
    val s2b1 = kStage2.b1
    val s2b2 = kStage2.b2
    val s2a1 = kStage2.a1
    val s2a2 = kStage2.a2

    for (f in 0 until maxFrames) {
      val base = f * channelCount
      var weightedSquareSum = 0.0
      for (ch in 0 until channelCount) {
        val raw = samples[base + ch]
        val weight = weights[ch]
        if (weight <= 0.0) continue

        val x = raw.toDouble()
        val y1 = s1b0 * x + s1Z1[ch]
        s1Z1[ch] = s1b1 * x - s1a1 * y1 + s1Z2[ch]
        s1Z2[ch] = s1b2 * x - s1a2 * y1

        val y2 = s2b0 * y1 + s2Z1[ch]
        s2Z1[ch] = s2b1 * y1 - s2a1 * y2 + s2Z2[ch]
        s2Z2[ch] = s2b2 * y1 - s2a2 * y2

        weightedSquareSum += weight * y2 * y2
      }
      hopAccumEnergy += weightedSquareSum
      hopFramePos++
      totalFrames++
      if (hopFramePos >= hopFrames) {
        appendSubBlockEnergy(hopAccumEnergy / hopFramePos)
        hopAccumEnergy = 0.0
        hopFramePos = 0
      }
    }
  }

  fun processPcm16(samples: ShortArray, frameCount: Int) {
    val maxFrames = minOf(frameCount, samples.size / channelCount)
    if (maxFrames <= 0) return
    val needed = maxFrames * channelCount
    if (pcm16FloatScratch.size < needed) {
      pcm16FloatScratch = FloatArray(needed)
    }
    val scratch = pcm16FloatScratch
    for (i in 0 until needed) {
      scratch[i] = samples[i] * INV_PCM16
    }
    processPcmFloat(scratch, maxFrames)
  }

  fun finish(): EbuR128Analyzer.LoudnessResult? {
    if (totalFrames <= 0L) return null

    // Handle tracks shorter than one 400 ms gating block by falling back to whole-track mean energy.
    if (subBlockCount == 0 && hopFramePos > 0) {
      appendSubBlockEnergy(hopAccumEnergy / hopFramePos)
      hopAccumEnergy = 0.0
      hopFramePos = 0
    } else if (subBlockCount < EbuR128Analyzer.SUB_BLOCKS_PER_GATING_BLOCK && hopFramePos > hopFrames / 2) {
      appendSubBlockEnergy(hopAccumEnergy / hopFramePos)
      hopAccumEnergy = 0.0
      hopFramePos = 0
    }

    val subArray = subBlockEnergies.copyOf(subBlockCount)
    val blockPowers: DoubleArray
    if (subArray.size >= EbuR128Analyzer.SUB_BLOCKS_PER_GATING_BLOCK) {
      val blockCount = subArray.size - EbuR128Analyzer.SUB_BLOCKS_PER_GATING_BLOCK + 1
      blockPowers = DoubleArray(blockCount)
      for (i in 0 until blockCount) {
        blockPowers[i] =
          (subArray[i] + subArray[i + 1] + subArray[i + 2] + subArray[i + 3]) /
            EbuR128Analyzer.SUB_BLOCKS_PER_GATING_BLOCK
      }
    } else if (subArray.isNotEmpty()) {
      var sum = 0.0
      for (p in subArray) sum += p
      blockPowers = doubleArrayOf(sum / subArray.size)
    } else {
      return null
    }

    val integratedLufs = EbuR128Analyzer.computeGatedLufsFromBlocks(blockPowers) ?: return null
    val peakLinear = truePeakDetector.maxObservedTruePeakLinear().coerceAtLeast(1e-6f)
    val peakDb = (20.0 * log10(peakLinear.toDouble())).toFloat()

    return EbuR128Analyzer.LoudnessResult(
      integratedLufs = integratedLufs,
      replayGainDb = (EbuR128Analyzer.REPLAYGAIN_2_TARGET_LUFS - integratedLufs).toFloat(),
      truePeakLinear = peakLinear,
      truePeakDb = peakDb,
      sampleRateHz = sampleRateHz,
      totalFrames = totalFrames,
      subBlockEnergies = subArray,
    )
  }

  private data class StageCoeffs(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
  )

  companion object {
    private const val INV_PCM16 = 1f / 32768f

    // Exact ITU-R BS.1770-4 analog prototype parameters for pre-warped bilinear transformation.
    private const val STAGE1_F0 = 1681.974450955533
    private const val STAGE1_GAIN_DB = 3.999843853973347
    private const val STAGE1_Q = 0.7071752369554196
    private const val STAGE2_F0 = 38.13547087602444
    private const val STAGE2_Q = 0.5003270373238773

    private fun createStage1ShelfCoeffs(sampleRateHz: Int): StageCoeffs {
      val vh = 10.0.pow(STAGE1_GAIN_DB / 20.0)
      val vb = vh.pow(0.4996667741545416)
      val k = tan(PI * STAGE1_F0 / sampleRateHz.toDouble())
      val kSq = k * k
      val a0 = 1.0 + k / STAGE1_Q + kSq
      return StageCoeffs(
        b0 = (vh + vb * k / STAGE1_Q + kSq) / a0,
        b1 = 2.0 * (kSq - vh) / a0,
        b2 = (vh - vb * k / STAGE1_Q + kSq) / a0,
        a1 = 2.0 * (kSq - 1.0) / a0,
        a2 = (1.0 - k / STAGE1_Q + kSq) / a0,
      )
    }

    private fun createStage2RlbCoeffs(sampleRateHz: Int): StageCoeffs {
      val k = tan(PI * STAGE2_F0 / sampleRateHz.toDouble())
      val kSq = k * k
      val a0 = 1.0 + k / STAGE2_Q + kSq
      return StageCoeffs(
        b0 = 1.0,
        b1 = -2.0,
        b2 = 1.0,
        a1 = 2.0 * (kSq - 1.0) / a0,
        a2 = (1.0 - k / STAGE2_Q + kSq) / a0,
      )
    }
  }
}
