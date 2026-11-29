package com.droidamp.player.audio.audiophile

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.domain.model.Bs2bPreset
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Clean-room first-order IIR Bauer stereophonic-to-binaural (BS2B) crossfeed processor.
 *
 * Designed for correlated mono unity across the full frequency spectrum: direct-path high-shelf
 * plus opposite-channel low-pass crossfeed share an identical bilinear pole so mono signals (`L == R`)
 * sum to 0.0 dB at every frequency while stereophonic highs remain separated and low frequencies
 * receive realistic interaural attenuation (`feedDb` dB at DC below `cutoffHz`).
 */
@UnstableApi
class Bs2bCrossfeedProcessor : BaseAudioProcessor() {

  @Volatile private var preset: Bs2bPreset = Bs2bPreset.OFF
  @Volatile private var customCutoffHz: Int = DEFAULT_CUTOFF_HZ
  @Volatile private var customFeedDb: Float = DEFAULT_FEED_DB
  @Volatile private var headphonesOnlyBypass: Boolean = false
  @Volatile private var abTrueBypass: Boolean = false
  @Volatile private var bitPerfectBypass: Boolean = false

  @Volatile private var b0Lo: Double = 1.0
  @Volatile private var b1Lo: Double = 0.0
  @Volatile private var b0X: Double = 0.0
  @Volatile private var b1X: Double = 0.0
  @Volatile private var a1: Double = 0.0

  private var wLoL: Double = 0.0
  private var wLoR: Double = 0.0
  private var wXL: Double = 0.0
  private var wXR: Double = 0.0
  private var wasPassThroughLastBuffer: Boolean = true

  fun setConfig(
    preset: Bs2bPreset,
    customCutoffHz: Int = this.customCutoffHz,
    customFeedDb: Float = this.customFeedDb,
  ) {
    this.preset = preset
    this.customCutoffHz = customCutoffHz.coerceIn(MIN_CUTOFF_HZ, MAX_CUTOFF_HZ)
    this.customFeedDb = customFeedDb.coerceIn(MIN_FEED_DB, MAX_FEED_DB)
    recomputeCoefficients()
  }

  fun setRoutingBypass(headphonesOnlyBypass: Boolean) {
    this.headphonesOnlyBypass = headphonesOnlyBypass
  }

  fun setBypassState(
    abTrueBypass: Boolean = this.abTrueBypass,
    bitPerfectBypass: Boolean = this.bitPerfectBypass,
  ) {
    this.abTrueBypass = abTrueBypass
    this.bitPerfectBypass = bitPerfectBypass
  }

  fun isEffectivelyEngaged(): Boolean =
    AudiophileFeatureFlags.ENABLE_BS2B_CROSSFEED &&
      preset != Bs2bPreset.OFF &&
      !headphonesOnlyBypass &&
      !abTrueBypass &&
      !bitPerfectBypass

  fun activeParameters(): Pair<Int, Float> =
    when (preset) {
      Bs2bPreset.CUSTOM -> customCutoffHz to customFeedDb
      else -> preset.cutoffHz to preset.feedDb
    }

  override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
    if (!AudiophileFeatureFlags.ENABLE_BS2B_CROSSFEED || bitPerfectBypass) {
      return AudioFormat.NOT_SET
    }
    if (inputAudioFormat.channelCount != 2) {
      return AudioFormat.NOT_SET
    }
    return when (inputAudioFormat.encoding) {
      C.ENCODING_PCM_FLOAT,
      C.ENCODING_PCM_16BIT -> {
        recomputeCoefficients(inputAudioFormat.sampleRate)
        inputAudioFormat
      }
      else -> AudioFormat.NOT_SET
    }
  }

  override fun onFlush(streamMetadata: StreamMetadata) {
    resetFilterState()
    recomputeCoefficients()
  }

  override fun onReset() {
    resetFilterState()
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining <= 0) return

    if (!isEffectivelyEngaged()) {
      if (!wasPassThroughLastBuffer) {
        resetFilterState()
        wasPassThroughLastBuffer = true
      }
      val out = replaceOutputBuffer(remaining)
      out.put(inputBuffer)
      out.flip()
      return
    }

    if (wasPassThroughLastBuffer) {
      resetFilterState()
      recomputeCoefficients()
      wasPassThroughLastBuffer = false
    }

    val cB0Lo = b0Lo
    val cB1Lo = b1Lo
    val cB0X = b0X
    val cB1X = b1X
    val cA1 = a1

    val out = replaceOutputBuffer(remaining)
    when (inputAudioFormat.encoding) {
      C.ENCODING_PCM_FLOAT -> {
        val frames = remaining / (2 * Float.SIZE_BYTES)
        for (i in 0 until frames) {
          val inL = inputBuffer.getFloat().toDouble()
          val inR = inputBuffer.getFloat().toDouble()

          val loL = cB0Lo * inL + wLoL
          wLoL = cB1Lo * inL - cA1 * loL
          val loR = cB0Lo * inR + wLoR
          wLoR = cB1Lo * inR - cA1 * loR

          val xL = cB0X * inL + wXL
          wXL = cB1X * inL - cA1 * xL
          val xR = cB0X * inR + wXR
          wXR = cB1X * inR - cA1 * xR

          out.putFloat((loL + xR).toFloat())
          out.putFloat((loR + xL).toFloat())
        }
      }
      C.ENCODING_PCM_16BIT -> {
        val frames = remaining / (2 * Short.SIZE_BYTES)
        for (i in 0 until frames) {
          val inL = inputBuffer.getShort().toDouble() * INV_PCM16
          val inR = inputBuffer.getShort().toDouble() * INV_PCM16

          val loL = cB0Lo * inL + wLoL
          wLoL = cB1Lo * inL - cA1 * loL
          val loR = cB0Lo * inR + wLoR
          wLoR = cB1Lo * inR - cA1 * loR

          val xL = cB0X * inL + wXL
          wXL = cB1X * inL - cA1 * xL
          val xR = cB0X * inR + wXR
          wXR = cB1X * inR - cA1 * xR

          val sL = ((loL + xR) * 32768.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
          val sR = ((loR + xL) * 32768.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
          out.putShort(sL.toShort())
          out.putShort(sR.toShort())
        }
      }
      else -> out.put(inputBuffer)
    }
    out.flip()
  }

  private fun recomputeCoefficients(sampleRateOverride: Int = inputAudioFormat.sampleRate) {
    val sr = sampleRateOverride
    if (sr <= 0) return

    val (cutoff, feed) = activeParameters()
    val safeCutoff = cutoff.coerceIn(MIN_CUTOFF_HZ, min(MAX_CUTOFF_HZ, (sr / 3).coerceAtLeast(MIN_CUTOFF_HZ))).toDouble()
    val safeFeed = feed.coerceIn(MIN_FEED_DB, MAX_FEED_DB).toDouble()

    val fRatio = 10.0.pow(safeFeed / 20.0)
    val dGain = fRatio / (1.0 + fRatio)
    val xGain = 1.0 / (1.0 + fRatio)

    val k = tan(PI * safeCutoff / sr.toDouble())
    val denom = 1.0 + k
    a1 = (k - 1.0) / denom
    b0Lo = (1.0 + dGain * k) / denom
    b1Lo = (dGain * k - 1.0) / denom
    b0X = (xGain * k) / denom
    b1X = b0X
  }

  private fun resetFilterState() {
    wLoL = 0.0
    wLoR = 0.0
    wXL = 0.0
    wXR = 0.0
  }

  companion object {
    const val DEFAULT_CUTOFF_HZ = 700
    const val DEFAULT_FEED_DB = 4.5f
    const val MIN_CUTOFF_HZ = 300
    const val MAX_CUTOFF_HZ = 2_000
    const val MIN_FEED_DB = 1.0f
    const val MAX_FEED_DB = 15.0f
    private const val INV_PCM16 = 1.0 / 32768.0
  }
}
