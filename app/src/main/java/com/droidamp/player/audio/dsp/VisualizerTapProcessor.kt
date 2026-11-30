package com.droidamp.player.audio.dsp

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags
import com.droidamp.player.audio.audiophile.TruePeakDetector
import com.droidamp.player.audio.audiophile.TruePeakSnapshot
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.domain.model.VisualizerMode
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

@OptIn(UnstableApi::class)
class VisualizerTapProcessor @JvmOverloads constructor(
  val ringBuffer: LockFreeAudioRingBuffer = LockFreeAudioRingBuffer(),
  val fft: Radix2Fft = Radix2Fft(),
  private val nanoTimeProvider: () -> Long = System::nanoTime,
  val truePeakDetector: TruePeakDetector = TruePeakDetector(),
) : BaseAudioProcessor() {
  @Volatile
  var bitPerfectBypass: Boolean = false

  @Volatile
  var limiterGainReductionProvider: () -> Float = { 0f }

  @Volatile
  var activeVisualizerMode: VisualizerMode = VisualizerMode.SPECTRUM

  @Volatile
  var capturePcmForVisualizer: Boolean = true

  @Volatile
  private var activeSampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ

  // Reader-thread scratch buffers (never touched by the audio render thread).
  private val readerLock = Any()
  private val sampleWindow = FloatArray(fft.size)
  private val fftReal = FloatArray(fft.size)
  private val fftImag = FloatArray(fft.size)
  private val magnitudes = FloatArray(fft.size / 2)
  private val smoothedBars = FloatArray(VisualizerFrame.SPECTRUM_BAR_COUNT)
  private val peakDots = FloatArray(VisualizerFrame.SPECTRUM_BAR_COUNT)
  private val cachedBandLowBins = IntArray(VisualizerFrame.SPECTRUM_BAR_COUNT)
  private val cachedBandHighBins = IntArray(VisualizerFrame.SPECTRUM_BAR_COUNT)
  private var cachedBinSampleRateHz: Int = -1
  private var readCursorPos: Long = 0L
  private var lastReadNanos: Long = 0L

  fun setVisualizerConfig(
    mode: VisualizerMode,
    capturePcm: Boolean,
  ) {
    activeVisualizerMode = mode
    capturePcmForVisualizer = capturePcm
    truePeakDetector.fullPrecisionMeteringEnabled =
      capturePcm && mode == VisualizerMode.VU_TRUE_PEAK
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
      return AudioProcessor.AudioFormat.NOT_SET
    }
    activeSampleRateHz = inputAudioFormat.sampleRate
    if (AudiophileFeatureFlags.ENABLE_TRUE_PEAK_METERING) {
      truePeakDetector.configure(inputAudioFormat.sampleRate)
    }
    return inputAudioFormat
  }

  override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
    activeSampleRateHz =
      if (inputAudioFormat != AudioProcessor.AudioFormat.NOT_SET && inputAudioFormat.sampleRate > 0) {
        inputAudioFormat.sampleRate
      } else {
        DEFAULT_SAMPLE_RATE_HZ
      }
    ringBuffer.clear()
    truePeakDetector.resetMetersPreservingClip()
    synchronized(readerLock) {
      readCursorPos = 0L
      lastReadNanos = 0L
    }
  }

  override fun onReset() {
    ringBuffer.clear()
    truePeakDetector.resetAll()
    activeSampleRateHz = DEFAULT_SAMPLE_RATE_HZ
    synchronized(readerLock) {
      readCursorPos = 0L
      lastReadNanos = 0L
    }
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining <= 0) return

    val format = inputAudioFormat
    val startPos = inputBuffer.position()
    val shouldWriteRing =
      capturePcmForVisualizer &&
        (activeVisualizerMode == VisualizerMode.SPECTRUM || activeVisualizerMode == VisualizerMode.OSCILLOSCOPE)
    when (format.encoding) {
      C.ENCODING_PCM_16BIT -> {
        if (shouldWriteRing) {
          ringBuffer.writeInterleavedPcm16(
            buffer = inputBuffer,
            startOffset = startPos,
            byteCount = remaining,
            channelCount = format.channelCount,
          )
        }
        if (AudiophileFeatureFlags.ENABLE_TRUE_PEAK_METERING) {
          truePeakDetector.processInterleavedPcm16(
            buffer = inputBuffer,
            startOffset = startPos,
            byteCount = remaining,
            channelCount = format.channelCount,
          )
        }
      }
      C.ENCODING_PCM_FLOAT -> {
        if (shouldWriteRing) {
          ringBuffer.writeInterleavedPcmFloat(
            buffer = inputBuffer,
            startOffset = startPos,
            byteCount = remaining,
            channelCount = format.channelCount,
          )
        }
        if (AudiophileFeatureFlags.ENABLE_TRUE_PEAK_METERING) {
          truePeakDetector.processInterleavedFloat(
            buffer = inputBuffer,
            startOffset = startPos,
            byteCount = remaining,
            channelCount = format.channelCount,
          )
        }
      }
    }

    val out = replaceOutputBuffer(remaining)
    if (inputBuffer.order() == out.order()) {
      out.put(inputBuffer)
      out.flip()
      return
    }
    when (format.encoding) {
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

  fun readVisualizerFrame(isPlaying: Boolean): VisualizerFrame =
    synchronized(readerLock) {
      if (!isPlaying) {
        readCursorPos = 0L
        lastReadNanos = 0L
        return decayToSilentLocked()
      }

      val mode = activeVisualizerMode
      if (mode == VisualizerMode.OFF) {
        return VisualizerFrame.SILENT
      }
      if (mode == VisualizerMode.VU_TRUE_PEAK || !capturePcmForVisualizer) {
        val tp =
          if (AudiophileFeatureFlags.ENABLE_TRUE_PEAK_METERING) {
            truePeakDetector.readSnapshot(isPlaying = true)
          } else {
            TruePeakSnapshot.SILENT
          }
        return VisualizerFrame(
          spectrumBars = EMPTY_SPECTRUM_BARS,
          peakDots = EMPTY_SPECTRUM_BARS,
          waveform = EMPTY_WAVEFORM,
          leftRmsDb = tp.leftRmsDb,
          rightRmsDb = tp.rightRmsDb,
          leftTruePeakDbtp = tp.leftTruePeakDbtp,
          rightTruePeakDbtp = tp.rightTruePeakDbtp,
          leftPeakHoldDbtp = tp.leftPeakHoldDbtp,
          rightPeakHoldDbtp = tp.rightPeakHoldDbtp,
          limiterGainReductionDb = limiterGainReductionProvider(),
          clippedSticky = tp.clippedSticky,
        )
      }

      val latestWrite = ringBuffer.latestWritePosition()
      if (latestWrite <= 0L) {
        return decayToSilentLocked()
      }

      val sampleRate = activeSampleRateHz.coerceAtLeast(8000)
      val nowNanos = nanoTimeProvider()
      val maxLagSamples = (ringBuffer.capacity / 2).toLong()
      val targetLagSamples =
        minOf(
          (sampleRate.toLong() * PLAYBACK_LAG_TARGET_MS) / 1000L,
          (latestWrite - fft.size.toLong()).coerceAtLeast(0L),
        )
      val minCursor =
        maxOf(
          fft.size.toLong().coerceAtMost(latestWrite),
          latestWrite - maxLagSamples,
        )

      if (readCursorPos <= 0L || readCursorPos > latestWrite || lastReadNanos == 0L) {
        readCursorPos = (latestWrite - targetLagSamples).coerceIn(minCursor, latestWrite)
      } else {
        val dtNanos = (nowNanos - lastReadNanos).coerceIn(0L, MAX_FRAME_DT_NANOS)
        val advanceSamples = (dtNanos * sampleRate.toLong()) / 1_000_000_000L
        readCursorPos = (readCursorPos + advanceSamples).coerceIn(minCursor, latestWrite)
      }
      lastReadNanos = nowNanos

      val available = ringBuffer.readWindowEndingAt(readCursorPos, sampleWindow)
      if (available == 0) {
        return decayToSilentLocked()
      }
      if (available < 0) {
        // Extreme write contention: hold previous bars/peaks without zeroing.
        val tp =
          if (AudiophileFeatureFlags.ENABLE_TRUE_PEAK_METERING) {
            truePeakDetector.readSnapshot(isPlaying = true)
          } else {
            TruePeakSnapshot.SILENT
          }
        return if (isAllZeroLocked() && tp == TruePeakSnapshot.SILENT) {
          VisualizerFrame.SILENT
        } else {
          VisualizerFrame(
            spectrumBars = smoothedBars.copyOf(),
            peakDots = peakDots.copyOf(),
            waveform = EMPTY_WAVEFORM,
            leftRmsDb = tp.leftRmsDb,
            rightRmsDb = tp.rightRmsDb,
            leftTruePeakDbtp = tp.leftTruePeakDbtp,
            rightTruePeakDbtp = tp.rightTruePeakDbtp,
            leftPeakHoldDbtp = tp.leftPeakHoldDbtp,
            rightPeakHoldDbtp = tp.rightPeakHoldDbtp,
            limiterGainReductionDb = limiterGainReductionProvider(),
            clippedSticky = tp.clippedSticky,
          )
        }
      }

      if (mode == VisualizerMode.SPECTRUM) {
        fft.computeSpectrumMagnitudes(sampleWindow, fftReal, fftImag, magnitudes)
        ensureSpectrumBandBinsLocked(sampleRate)

        for (band in 0 until VisualizerFrame.SPECTRUM_BAR_COUNT) {
          val lowBin = cachedBandLowBins[band]
          val highBin = cachedBandHighBins[band]

          var bandMag = 0f
          for (bin in lowBin..highBin) {
            if (magnitudes[bin] > bandMag) {
              bandMag = magnitudes[bin]
            }
          }

          val db = 20f * log10(bandMag.coerceAtLeast(MAGNITUDE_FLOOR))
          val target = ((db - MIN_DB) / (MAX_DB - MIN_DB)).coerceIn(0f, 1f)
          val decayed = (smoothedBars[band] - ACTIVE_BAR_DECAY).coerceAtLeast(0f)
          smoothedBars[band] = maxOf(target, decayed)
          peakDots[band] = maxOf(smoothedBars[band], (peakDots[band] - ACTIVE_PEAK_DECAY).coerceAtLeast(0f))
        }
      }

      val waveform = FloatArray(VisualizerFrame.WAVEFORM_SAMPLE_COUNT)
      val waveCount = minOf(available, WAVEFORM_WINDOW_SAMPLES)
      val tailStart = sampleWindow.size - waveCount
      for (i in 0 until VisualizerFrame.WAVEFORM_SAMPLE_COUNT) {
        val offset =
          if (waveCount <= 1) {
            0
          } else {
            (i * (waveCount - 1)) / (VisualizerFrame.WAVEFORM_SAMPLE_COUNT - 1)
          }
        waveform[i] = sampleWindow[tailStart + offset].coerceIn(-1f, 1f)
      }

      val tp =
        if (AudiophileFeatureFlags.ENABLE_TRUE_PEAK_METERING) {
          truePeakDetector.readSnapshot(isPlaying = true)
        } else {
          TruePeakSnapshot.SILENT
        }
      return VisualizerFrame(
        spectrumBars = if (mode == VisualizerMode.SPECTRUM) smoothedBars.copyOf() else EMPTY_SPECTRUM_BARS,
        peakDots = if (mode == VisualizerMode.SPECTRUM) peakDots.copyOf() else EMPTY_SPECTRUM_BARS,
        waveform = waveform,
        leftRmsDb = tp.leftRmsDb,
        rightRmsDb = tp.rightRmsDb,
        leftTruePeakDbtp = tp.leftTruePeakDbtp,
        rightTruePeakDbtp = tp.rightTruePeakDbtp,
        leftPeakHoldDbtp = tp.leftPeakHoldDbtp,
        rightPeakHoldDbtp = tp.rightPeakHoldDbtp,
        limiterGainReductionDb = limiterGainReductionProvider(),
        clippedSticky = tp.clippedSticky,
      )
    }

  private fun ensureSpectrumBandBinsLocked(sampleRate: Int) {
    if (cachedBinSampleRateHz == sampleRate) return
    val maxFreq = minOf(MAX_VISUALIZER_FREQ_HZ, sampleRate * 0.48f)
    val minFreq = minOf(MIN_VISUALIZER_FREQ_HZ, maxFreq * 0.25f)
    val ratio = maxFreq / minFreq
    val binHz = sampleRate.toFloat() / fft.size.toFloat()
    val maxBin = magnitudes.size - 1
    for (band in 0 until VisualizerFrame.SPECTRUM_BAR_COUNT) {
      val fLow = minFreq * ratio.pow(band.toFloat() / VisualizerFrame.SPECTRUM_BAR_COUNT)
      val fHigh = minFreq * ratio.pow((band + 1).toFloat() / VisualizerFrame.SPECTRUM_BAR_COUNT)
      val lowBin = floor(fLow / binHz).toInt().coerceIn(1, maxBin)
      val highBin = ceil(fHigh / binHz).toInt().coerceIn(lowBin, maxBin)
      cachedBandLowBins[band] = lowBin
      cachedBandHighBins[band] = highBin
    }
    cachedBinSampleRateHz = sampleRate
  }

  fun clearClipIndicator() {
    truePeakDetector.clearClipLatch()
  }

  fun resetVisualizer() {
    truePeakDetector.resetAll()
    synchronized(readerLock) {
      smoothedBars.fill(0f)
      peakDots.fill(0f)
      readCursorPos = 0L
      lastReadNanos = 0L
    }
  }

  private fun decayToSilentLocked(): VisualizerFrame {
    var anyNonZero = false
    for (i in 0 until VisualizerFrame.SPECTRUM_BAR_COUNT) {
      val nextBar = (smoothedBars[i] - PAUSED_BAR_DECAY).coerceAtLeast(0f)
      val nextPeak = (peakDots[i] - PAUSED_PEAK_DECAY).coerceAtLeast(0f)
      smoothedBars[i] = nextBar
      peakDots[i] = nextPeak
      if (nextBar > 0f || nextPeak > 0f) {
        anyNonZero = true
      }
    }
    val tp =
      if (AudiophileFeatureFlags.ENABLE_TRUE_PEAK_METERING) {
        truePeakDetector.readSnapshot(isPlaying = false)
      } else {
        TruePeakSnapshot.SILENT
      }
    val metersSettled =
      tp.leftRmsDb <= -59.9f &&
        tp.rightRmsDb <= -59.9f &&
        tp.leftTruePeakDbtp <= -59.9f &&
        tp.rightTruePeakDbtp <= -59.9f &&
        tp.leftPeakHoldDbtp <= -59.9f &&
        tp.rightPeakHoldDbtp <= -59.9f
    return if (!anyNonZero && metersSettled && !tp.clippedSticky) {
      VisualizerFrame.SILENT
    } else {
      VisualizerFrame(
        spectrumBars = smoothedBars.copyOf(),
        peakDots = peakDots.copyOf(),
        waveform = EMPTY_WAVEFORM,
        leftRmsDb = tp.leftRmsDb,
        rightRmsDb = tp.rightRmsDb,
        leftTruePeakDbtp = tp.leftTruePeakDbtp,
        rightTruePeakDbtp = tp.rightTruePeakDbtp,
        leftPeakHoldDbtp = tp.leftPeakHoldDbtp,
        rightPeakHoldDbtp = tp.rightPeakHoldDbtp,
        limiterGainReductionDb = 0f,
        clippedSticky = tp.clippedSticky,
      )
    }
  }

  private fun isAllZeroLocked(): Boolean {
    for (i in 0 until VisualizerFrame.SPECTRUM_BAR_COUNT) {
      if (smoothedBars[i] > 0f || peakDots[i] > 0f) return false
    }
    return true
  }

  companion object {
    const val DEFAULT_SAMPLE_RATE_HZ = 44_100
    private val EMPTY_SPECTRUM_BARS = FloatArray(VisualizerFrame.SPECTRUM_BAR_COUNT)
    private val EMPTY_WAVEFORM = FloatArray(VisualizerFrame.WAVEFORM_SAMPLE_COUNT)
    private const val MIN_VISUALIZER_FREQ_HZ = 50f
    private const val MAX_VISUALIZER_FREQ_HZ = 16_000f
    private const val MIN_DB = -60f
    private const val MAX_DB = 0f
    private const val MAGNITUDE_FLOOR = 1e-6f
    private const val ACTIVE_BAR_DECAY = 0.08f
    private const val ACTIVE_PEAK_DECAY = 0.025f
    private const val PAUSED_BAR_DECAY = 0.08f
    private const val PAUSED_PEAK_DECAY = 0.03f
    private const val WAVEFORM_WINDOW_SAMPLES = 256
    private const val PLAYBACK_LAG_TARGET_MS = 65L
    private const val MAX_FRAME_DT_NANOS = 120_000_000L
  }
}
