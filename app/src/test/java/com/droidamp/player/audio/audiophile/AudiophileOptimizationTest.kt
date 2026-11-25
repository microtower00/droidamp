package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.dsp.VisualizerTapProcessor
import com.droidamp.player.domain.model.VisualizerMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

@OptIn(UnstableApi::class)
class AudiophileOptimizationTest {

  private fun stereoSinePcmFloatBuffer(
    sampleRateHz: Int = 44_100,
    freqHz: Float = 1_000f,
    amplitude: Float = 0.5f,
    frames: Int = 2048,
  ): ByteBuffer {
    val buf = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until frames) {
      val s = (sin(2.0 * PI * freqHz * i / sampleRateHz) * amplitude).toFloat()
      buf.putFloat(s)
      buf.putFloat(s)
    }
    buf.flip()
    return buf
  }

  @Test
  fun visualizerTapProcessor_modeAndCaptureGating_skipsUnneededWorkAndPreservesVu() {
    val processor = VisualizerTapProcessor()
    processor.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
    processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

    // VU_TRUE_PEAK skips PCM ring capture and FFT while still reporting VU + TruePeak levels.
    processor.setVisualizerConfig(mode = VisualizerMode.VU_TRUE_PEAK, capturePcm = true)
    processor.queueInput(stereoSinePcmFloatBuffer(amplitude = 0.6f))
    val vuFrame = processor.readVisualizerFrame(isPlaying = true)
    assertTrue(vuFrame.leftRmsDb > -20f)
    assertTrue(vuFrame.rightRmsDb > -20f)
    assertTrue(vuFrame.spectrumBars.all { it == 0f })
    assertTrue(vuFrame.waveform.all { it == 0f })

    // OSCILLOSCOPE skips FFT spectrum calculation while populating waveform + VU.
    processor.setVisualizerConfig(mode = VisualizerMode.OSCILLOSCOPE, capturePcm = true)
    processor.queueInput(stereoSinePcmFloatBuffer(freqHz = 440f, amplitude = 0.5f))
    val oscFrame = processor.readVisualizerFrame(isPlaying = true)
    assertTrue(oscFrame.waveform.any { it != 0f })
    assertTrue(oscFrame.spectrumBars.all { it == 0f })

    // SPECTRUM populates both spectrumBars (using cached sample-rate bin table) and waveform.
    processor.setVisualizerConfig(mode = VisualizerMode.SPECTRUM, capturePcm = true)
    processor.queueInput(stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.7f))
    val specFrame = processor.readVisualizerFrame(isPlaying = true)
    assertTrue(specFrame.spectrumBars.any { it > 0.05f })
    assertTrue(specFrame.waveform.any { it != 0f })

    // capturePcm = false keeps DSP VU alive while avoiding FFT/waveform work when deck hidden.
    processor.setVisualizerConfig(mode = VisualizerMode.SPECTRUM, capturePcm = false)
    processor.queueInput(stereoSinePcmFloatBuffer(freqHz = 1_000f, amplitude = 0.5f))
    val hiddenFrame = processor.readVisualizerFrame(isPlaying = true)
    assertTrue(hiddenFrame.leftRmsDb > -20f)
    assertEquals(0, hiddenFrame.spectrumBars.count { it > 0f })
    assertTrue(hiddenFrame.waveform.all { it == 0f })
  }
}
