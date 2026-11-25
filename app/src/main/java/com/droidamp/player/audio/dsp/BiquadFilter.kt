package com.droidamp.player.audio.dsp

import com.droidamp.player.domain.model.WinampEqSpec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class BiquadFilterType {
  PEAKING,
  LOW_SHELF,
  HIGH_SHELF,
  LOW_PASS,
  HIGH_PASS,
  NOTCH,
  ALL_PASS,
}

data class BiquadCoefficients(
  val b0: Double,
  val b1: Double,
  val b2: Double,
  val a1: Double,
  val a2: Double,
  val isBypassed: Boolean,
) {
  companion object {
    val UNITY =
      BiquadCoefficients(
        b0 = 1.0,
        b1 = 0.0,
        b2 = 0.0,
        a1 = 0.0,
        a2 = 0.0,
        isBypassed = true,
      )
  }
}

class BiquadState {
  var z1: Double = 0.0
  var z2: Double = 0.0

  fun process(
    x: Double,
    coeffs: BiquadCoefficients,
  ): Double {
    if (coeffs.isBypassed) return x
    val y = coeffs.b0 * x + z1
    var nz1 = coeffs.b1 * x - coeffs.a1 * y + z2
    var nz2 = coeffs.b2 * x - coeffs.a2 * y
    if (abs(nz1) < BiquadFilter.DENORMAL_THRESHOLD) nz1 = 0.0
    if (abs(nz2) < BiquadFilter.DENORMAL_THRESHOLD) nz2 = 0.0
    z1 = nz1
    z2 = nz2
    return y
  }

  fun reset() {
    z1 = 0.0
    z2 = 0.0
  }
}

object BiquadFilter {
  const val DEFAULT_Q = 1.4142135623730951 // sqrt(2.0), ~1 octave bandwidth
  const val NYQUIST_RATIO = 0.495
  const val VICANEK_CROSSOVER_RATIO = 0.15
  const val MIN_ACTIVE_GAIN_DB = 1e-4f
  const val MAX_PEQ_GAIN_DB = 24f
  const val DENORMAL_THRESHOLD = 1e-18

  /**
   * Dispatches any supported topology in 64-bit IEEE-754 floating point.
   */
  fun design(
    type: BiquadFilterType,
    sampleRateHz: Int,
    centerFreqHz: Double,
    gainDb: Float = 0f,
    q: Double = DEFAULT_Q,
    maxGainDb: Float = MAX_PEQ_GAIN_DB,
  ): BiquadCoefficients =
    when (type) {
      BiquadFilterType.PEAKING -> peakingEq(sampleRateHz, centerFreqHz, gainDb, q, maxGainDb)
      BiquadFilterType.LOW_SHELF -> lowShelf(sampleRateHz, centerFreqHz, gainDb, q, maxGainDb)
      BiquadFilterType.HIGH_SHELF -> highShelf(sampleRateHz, centerFreqHz, gainDb, q, maxGainDb)
      BiquadFilterType.LOW_PASS -> lowPass(sampleRateHz, centerFreqHz, q)
      BiquadFilterType.HIGH_PASS -> highPass(sampleRateHz, centerFreqHz, q)
      BiquadFilterType.NOTCH -> notch(sampleRateHz, centerFreqHz, q)
      BiquadFilterType.ALL_PASS -> allPass(sampleRateHz, centerFreqHz, q)
    }

  /**
   * Peaking EQ using RBJ Audio EQ Cookbook below 0.15 * fs and Vicanek matched-Z Nyquist
   * de-cramping above 0.15 * fs so high-frequency bells remain exact up to 0.495 * fs.
   */
  fun peakingEq(
    sampleRateHz: Int,
    centerFreqHz: Double,
    gainDb: Float,
    q: Double = DEFAULT_Q,
    maxGainDb: Float = WinampEqSpec.MAX_DB,
  ): BiquadCoefficients {
    if (
      sampleRateHz <= 0 ||
      centerFreqHz <= 0.0 ||
      centerFreqHz >= sampleRateHz * NYQUIST_RATIO ||
      q <= 0.0 ||
      !gainDb.isFinite() ||
      abs(gainDb) < MIN_ACTIVE_GAIN_DB
    ) {
      return BiquadCoefficients.UNITY
    }

    val safeMax = maxGainDb.coerceAtLeast(1f)
    val clampedDb = gainDb.coerceIn(-safeMax, safeMax).toDouble()
    if (centerFreqHz > sampleRateHz * VICANEK_CROSSOVER_RATIO) {
      return peakingEqMatchedZ(sampleRateHz, centerFreqHz, clampedDb, q)
    }

    val a = 10.0.pow(clampedDb / 40.0)
    val w0 = 2.0 * PI * centerFreqHz / sampleRateHz.toDouble()
    val cosW0 = cos(w0)
    val alpha = sin(w0) / (2.0 * q)

    val b0 = 1.0 + alpha * a
    val b1 = -2.0 * cosW0
    val b2 = 1.0 - alpha * a
    val a0 = 1.0 + alpha / a
    val a1 = -2.0 * cosW0
    val a2 = 1.0 - alpha / a

    val invA0 = 1.0 / a0
    return BiquadCoefficients(
      b0 = b0 * invA0,
      b1 = b1 * invA0,
      b2 = b2 * invA0,
      a1 = a1 * invA0,
      a2 = a2 * invA0,
      isBypassed = false,
    )
  }

  private fun peakingEqMatchedZ(
    sampleRateHz: Int,
    centerFreqHz: Double,
    gainDb: Double,
    q: Double,
  ): BiquadCoefficients {
    val w0 = 2.0 * PI * centerFreqHz / sampleRateHz.toDouble()
    val a = 10.0.pow(gainDb / 40.0)
    val g = a * a // linear gain at centerFreqHz

    // Symmetric analog damping zeta = 1 / (2 * Q * A) matches RBJ H(s) pole placement
    val zeta = 1.0 / (2.0 * q * a)
    val qDen = w0 * zeta
    val r = exp(-qDen)
    val a2 = r * r
    val a1 =
      if (zeta <= 1.0) {
        -2.0 * r * cos(w0 * sqrt(1.0 - zeta * zeta))
      } else {
        -2.0 * r * cosh(w0 * sqrt(zeta * zeta - 1.0))
      }

    val a0Sum = (1.0 + a1 + a2)
    val a1Diff = (1.0 - a1 + a2)
    val bigA0 = a0Sum * a0Sum
    val bigA1 = a1Diff * a1Diff
    val sinHalf = sin(w0 * 0.5)
    val phi0 = sinHalf * sinHalf
    val sinW0Sq = 4.0 * phi0 * (1.0 - phi0)
    val rA0 = bigA0 * (1.0 - phi0) + bigA1 * phi0 - 4.0 * a2 * sinW0Sq

    // Continuous-time Lorentzian gain squared at Nyquist (w = pi) avoids bilinear zero-crush
    val u = PI / w0
    val polyReSq = (1.0 - u * u) * (1.0 - u * u)
    val numNyq = polyReSq + (a * u / q) * (a * u / q)
    val denNyq = polyReSq + (u / (q * a)) * (u / (q * a))
    val nyqGainSq = (numNyq / denNyq).coerceIn(1e-6, 1e6)

    val bigB0 = bigA0
    val bigB1 = bigA1 * nyqGainSq
    val targetAtW0 = g * g * rA0

    val sqrtB0 = sqrt(bigB0)
    val sqrtB1 = sqrt(bigB1)
    val s = 0.5 * (sqrtB0 + sqrtB1)
    val b1 = 0.5 * (sqrtB0 - sqrtB1)
    val fourB0B2 =
      if (sinW0Sq > 1e-12) {
        (bigB0 * (1.0 - phi0) + bigB1 * phi0 - targetAtW0) / sinW0Sq
      } else {
        0.0
      }

    // If an extreme deep cut squeezes fourB0B2 slightly past S^2, blend smoothly to RBJ
    val disc = s * s - fourB0B2
    if (disc < 0.0) {
      val cosW0 = cos(w0)
      val alpha = sin(w0) / (2.0 * q)
      val rb0 = 1.0 + alpha * a
      val rb1 = -2.0 * cosW0
      val rb2 = 1.0 - alpha * a
      val invRa0 = 1.0 / (1.0 + alpha / a)
      return BiquadCoefficients(
        b0 = rb0 * invRa0,
        b1 = rb1 * invRa0,
        b2 = rb2 * invRa0,
        a1 = (-2.0 * cosW0) * invRa0,
        a2 = (1.0 - alpha / a) * invRa0,
        isBypassed = false,
      )
    }

    val sqrtDisc = sqrt(max(0.0, disc))
    val b0 = 0.5 * (s + sqrtDisc)
    val b2 = s - b0
    return BiquadCoefficients(
      b0 = b0,
      b1 = b1,
      b2 = b2,
      a1 = a1,
      a2 = a2,
      isBypassed = false,
    )
  }

  fun lowShelf(
    sampleRateHz: Int,
    centerFreqHz: Double,
    gainDb: Float,
    q: Double = 0.7071067811865476,
    maxGainDb: Float = MAX_PEQ_GAIN_DB,
  ): BiquadCoefficients {
    if (
      sampleRateHz <= 0 ||
      centerFreqHz <= 0.0 ||
      centerFreqHz >= sampleRateHz * NYQUIST_RATIO ||
      q <= 0.0 ||
      !gainDb.isFinite() ||
      abs(gainDb) < MIN_ACTIVE_GAIN_DB
    ) {
      return BiquadCoefficients.UNITY
    }
    val clampedDb = gainDb.coerceIn(-maxGainDb, maxGainDb).toDouble()
    val a = 10.0.pow(clampedDb / 40.0)
    val w0 = 2.0 * PI * centerFreqHz / sampleRateHz.toDouble()
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val alpha = sinW0 / (2.0 * q)
    val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

    val b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)
    val b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
    val b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)
    val a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
    val a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
    val a2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha

    val invA0 = 1.0 / a0
    return BiquadCoefficients(
      b0 = b0 * invA0,
      b1 = b1 * invA0,
      b2 = b2 * invA0,
      a1 = a1 * invA0,
      a2 = a2 * invA0,
      isBypassed = false,
    )
  }

  fun highShelf(
    sampleRateHz: Int,
    centerFreqHz: Double,
    gainDb: Float,
    q: Double = 0.7071067811865476,
    maxGainDb: Float = MAX_PEQ_GAIN_DB,
  ): BiquadCoefficients {
    if (
      sampleRateHz <= 0 ||
      centerFreqHz <= 0.0 ||
      centerFreqHz >= sampleRateHz * NYQUIST_RATIO ||
      q <= 0.0 ||
      !gainDb.isFinite() ||
      abs(gainDb) < MIN_ACTIVE_GAIN_DB
    ) {
      return BiquadCoefficients.UNITY
    }
    val clampedDb = gainDb.coerceIn(-maxGainDb, maxGainDb).toDouble()
    val a = 10.0.pow(clampedDb / 40.0)
    val w0 = 2.0 * PI * centerFreqHz / sampleRateHz.toDouble()
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val alpha = sinW0 / (2.0 * q)
    val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

    val b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)
    val b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
    val b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)
    val a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
    val a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
    val a2 = (a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha

    val invA0 = 1.0 / a0
    return BiquadCoefficients(
      b0 = b0 * invA0,
      b1 = b1 * invA0,
      b2 = b2 * invA0,
      a1 = a1 * invA0,
      a2 = a2 * invA0,
      isBypassed = false,
    )
  }

  fun lowPass(
    sampleRateHz: Int,
    centerFreqHz: Double,
    q: Double = 0.7071067811865476,
  ): BiquadCoefficients {
    if (
      sampleRateHz <= 0 ||
      centerFreqHz <= 0.0 ||
      centerFreqHz >= sampleRateHz * NYQUIST_RATIO ||
      q <= 0.0
    ) {
      return BiquadCoefficients.UNITY
    }
    val w0 = 2.0 * PI * centerFreqHz / sampleRateHz.toDouble()
    val cosW0 = cos(w0)
    val alpha = sin(w0) / (2.0 * q)

    val b0 = (1.0 - cosW0) * 0.5
    val b1 = 1.0 - cosW0
    val b2 = (1.0 - cosW0) * 0.5
    val a0 = 1.0 + alpha
    val a1 = -2.0 * cosW0
    val a2 = 1.0 - alpha

    val invA0 = 1.0 / a0
    return BiquadCoefficients(
      b0 = b0 * invA0,
      b1 = b1 * invA0,
      b2 = b2 * invA0,
      a1 = a1 * invA0,
      a2 = a2 * invA0,
      isBypassed = false,
    )
  }

  fun highPass(
    sampleRateHz: Int,
    centerFreqHz: Double,
    q: Double = 0.7071067811865476,
  ): BiquadCoefficients {
    if (
      sampleRateHz <= 0 ||
      centerFreqHz <= 0.0 ||
      centerFreqHz >= sampleRateHz * NYQUIST_RATIO ||
      q <= 0.0
    ) {
      return BiquadCoefficients.UNITY
    }
    val w0 = 2.0 * PI * centerFreqHz / sampleRateHz.toDouble()
    val cosW0 = cos(w0)
    val alpha = sin(w0) / (2.0 * q)

    val b0 = (1.0 + cosW0) * 0.5
    val b1 = -(1.0 + cosW0)
    val b2 = (1.0 + cosW0) * 0.5
    val a0 = 1.0 + alpha
    val a1 = -2.0 * cosW0
    val a2 = 1.0 - alpha

    val invA0 = 1.0 / a0
    return BiquadCoefficients(
      b0 = b0 * invA0,
      b1 = b1 * invA0,
      b2 = b2 * invA0,
      a1 = a1 * invA0,
      a2 = a2 * invA0,
      isBypassed = false,
    )
  }

  fun notch(
    sampleRateHz: Int,
    centerFreqHz: Double,
    q: Double = DEFAULT_Q,
  ): BiquadCoefficients {
    if (
      sampleRateHz <= 0 ||
      centerFreqHz <= 0.0 ||
      centerFreqHz >= sampleRateHz * NYQUIST_RATIO ||
      q <= 0.0
    ) {
      return BiquadCoefficients.UNITY
    }
    val w0 = 2.0 * PI * centerFreqHz / sampleRateHz.toDouble()
    val cosW0 = cos(w0)
    val alpha = sin(w0) / (2.0 * q)

    val b0 = 1.0
    val b1 = -2.0 * cosW0
    val b2 = 1.0
    val a0 = 1.0 + alpha
    val a1 = -2.0 * cosW0
    val a2 = 1.0 - alpha

    val invA0 = 1.0 / a0
    return BiquadCoefficients(
      b0 = b0 * invA0,
      b1 = b1 * invA0,
      b2 = b2 * invA0,
      a1 = a1 * invA0,
      a2 = a2 * invA0,
      isBypassed = false,
    )
  }

  fun allPass(
    sampleRateHz: Int,
    centerFreqHz: Double,
    q: Double = DEFAULT_Q,
  ): BiquadCoefficients {
    if (
      sampleRateHz <= 0 ||
      centerFreqHz <= 0.0 ||
      centerFreqHz >= sampleRateHz * NYQUIST_RATIO ||
      q <= 0.0
    ) {
      return BiquadCoefficients.UNITY
    }
    val w0 = 2.0 * PI * centerFreqHz / sampleRateHz.toDouble()
    val cosW0 = cos(w0)
    val alpha = sin(w0) / (2.0 * q)

    val b0 = 1.0 - alpha
    val b1 = -2.0 * cosW0
    val b2 = 1.0 + alpha
    val a0 = 1.0 + alpha
    val a1 = -2.0 * cosW0
    val a2 = 1.0 - alpha

    val invA0 = 1.0 / a0
    return BiquadCoefficients(
      b0 = b0 * invA0,
      b1 = b1 * invA0,
      b2 = b2 * invA0,
      a1 = a1 * invA0,
      a2 = a2 * invA0,
      isBypassed = false,
    )
  }

  /**
   * Exact numerical digital magnitude response in dB at [freqHz] using the `phi = sin^2(w/2)`
   * formulation (immune to floating-point cancellation near DC).
   */
  fun magnitudeDbAt(
    coeffs: BiquadCoefficients,
    freqHz: Double,
    sampleRateHz: Int,
  ): Double {
    if (coeffs.isBypassed || sampleRateHz <= 0 || freqHz <= 0.0) return 0.0
    val w = 2.0 * PI * freqHz / sampleRateHz.toDouble()
    if (w >= PI) {
      val numPi = coeffs.b0 - coeffs.b1 + coeffs.b2
      val denPi = 1.0 - coeffs.a1 + coeffs.a2
      val ratio = (numPi * numPi) / max(1e-24, denPi * denPi)
      return 10.0 * log10(max(1e-24, ratio))
    }
    val sinHalf = sin(w * 0.5)
    val phi = sinHalf * sinHalf
    val fourPhiOneMinusPhi = 4.0 * phi * (1.0 - phi)

    val sumB = coeffs.b0 + coeffs.b1 + coeffs.b2
    val diffB = coeffs.b0 - coeffs.b1 + coeffs.b2
    val numSq =
      sumB * sumB * (1.0 - phi) +
        diffB * diffB * phi -
        4.0 * coeffs.b0 * coeffs.b2 * fourPhiOneMinusPhi

    val sumA = 1.0 + coeffs.a1 + coeffs.a2
    val diffA = 1.0 - coeffs.a1 + coeffs.a2
    val denSq =
      sumA * sumA * (1.0 - phi) +
        diffA * diffA * phi -
        4.0 * coeffs.a2 * fourPhiOneMinusPhi

    val power = max(1e-24, numSq) / max(1e-24, denSq)
    return 10.0 * log10(power)
  }
}
