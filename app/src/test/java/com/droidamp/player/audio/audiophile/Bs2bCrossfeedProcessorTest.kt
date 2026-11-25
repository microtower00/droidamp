package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.domain.model.Bs2bPreset
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class Bs2bCrossfeedProcessorTest {

  @Test
  fun correlatedMonoSumsToUnityAcrossLowMidAndHighFrequencies() {
    val sampleRate = 48_000
    val processor = Bs2bCrossfeedProcessor().apply {
      setConfig(Bs2bPreset.JAN_MEIER)
      configure(AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
      flush(StreamMetadata.DEFAULT)
    }

    for (freqHz in listOf(80.0, 650.0, 4_000.0)) {
      val monoFrames = 4_096
      val input = FloatArray(monoFrames * 2)
      for (i in 0 until monoFrames) {
        val sample = (0.5 * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat()
        input[i * 2] = sample
        input[i * 2 + 1] = sample
      }

      val output = processFloat(processor, input)
      var maxDiff = 0f
      for (i in input.indices) {
        maxDiff = maxOf(maxDiff, abs(output[i] - input[i]))
      }
      assertTrue("Mono signal at $freqHz Hz altered by $maxDiff", maxDiff < 1e-4f)
    }
  }

  @Test
  fun hardPannedLowFrequencyCrossfeedsWhileHighFrequencyStaysSeparated() {
    val sampleRate = 48_000
    val processor = Bs2bCrossfeedProcessor().apply {
      setConfig(Bs2bPreset.CHU_MOY)
      configure(AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
      flush(StreamMetadata.DEFAULT)
    }

    val lowFrames = 8_192
    val lowInput = FloatArray(lowFrames * 2)
    for (i in 0 until lowFrames) {
      lowInput[i * 2] = (0.8 * sin(2.0 * PI * 80.0 * i / sampleRate)).toFloat()
      lowInput[i * 2 + 1] = 0f
    }
    val lowOut = processFloat(processor, lowInput)
    val lowRightRms = rmsChannel(lowOut, channel = 1, startFrame = 4_096)
    val lowLeftRms = rmsChannel(lowOut, channel = 0, startFrame = 4_096)
    assertTrue("Expected audible low-frequency crossfeed on right channel, got $lowRightRms", lowRightRms > 0.18f)
    // Expect DC/low-freq L/R ratio close to Chu Moy 4.5 dB (~1.68x).
    assertEquals(1.68f, lowLeftRms / lowRightRms, 0.20f)

    processor.flush(StreamMetadata.DEFAULT)
    val highInput = FloatArray(lowFrames * 2)
    for (i in 0 until lowFrames) {
      highInput[i * 2] = (0.8 * sin(2.0 * PI * 10_000.0 * i / sampleRate)).toFloat()
      highInput[i * 2 + 1] = 0f
    }
    val highOut = processFloat(processor, highInput)
    val highRightRms = rmsChannel(highOut, channel = 1, startFrame = 4_096)
    val highLeftRms = rmsChannel(highOut, channel = 0, startFrame = 4_096)
    assertTrue("Expected high frequencies to stay separated on right channel, got $highRightRms", highRightRms < 0.04f)
    assertTrue("Expected high frequencies unattenuated on left channel, got $highLeftRms", highLeftRms > 0.5f)
  }

  @Test
  fun bypassFlagsProduceBitExactPassthrough() {
    val processor = Bs2bCrossfeedProcessor().apply {
      configure(AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
      flush(StreamMetadata.DEFAULT)
    }
    val input = FloatArray(512 * 2) { i ->
      (0.7 * sin(2.0 * PI * 120.0 * (i / 2) / 44_100)).toFloat()
    }

    // Preset OFF -> bit exact
    processor.setConfig(Bs2bPreset.OFF)
    assertFloatArrayExact(input, processFloat(processor, input))

    // Headphones-only routing bypass -> bit exact
    processor.setConfig(Bs2bPreset.JAN_MEIER)
    processor.setRoutingBypass(headphonesOnlyBypass = true)
    assertFloatArrayExact(input, processFloat(processor, input))

    // A/B true bypass -> bit exact
    processor.setRoutingBypass(headphonesOnlyBypass = false)
    processor.setBypassState(abTrueBypass = true)
    assertFloatArrayExact(input, processFloat(processor, input))
  }

  private fun processFloat(processor: Bs2bCrossfeedProcessor, samples: FloatArray): FloatArray {
    val buffer = ByteBuffer.allocateDirect(samples.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    samples.forEach { buffer.putFloat(it) }
    buffer.flip()
    processor.queueInput(buffer)
    val out = processor.output
    val result = FloatArray(out.remaining() / Float.SIZE_BYTES)
    for (i in result.indices) {
      result[i] = out.getFloat()
    }
    return result
  }

  private fun rmsChannel(interleaved: FloatArray, channel: Int, startFrame: Int): Float {
    var sumSq = 0.0
    var count = 0
    val totalFrames = interleaved.size / 2
    for (f in startFrame until totalFrames) {
      val v = interleaved[f * 2 + channel].toDouble()
      sumSq += v * v
      count++
    }
    return sqrt(sumSq / count.coerceAtLeast(1)).toFloat()
  }

  private fun assertFloatArrayExact(expected: FloatArray, actual: FloatArray) {
    assertEquals(expected.size, actual.size)
    for (i in expected.indices) {
      assertEquals("Sample mismatch at $i", expected[i], actual[i], 0f)
    }
  }
}
