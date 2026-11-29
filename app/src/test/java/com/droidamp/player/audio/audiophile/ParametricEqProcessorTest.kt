package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.dsp.BiquadFilterType
import com.droidamp.player.audio.dsp.DspTestHelpers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class ParametricEqProcessorTest {

  @Test
  fun parametricEq_appliesMultiBandCurve_andHonorsAbAndBitPerfectBypass() {
    val peq = ParametricEqProcessor()
    DspTestHelpers.configureAndFlush(peq, 48_000, 1, C.ENCODING_PCM_FLOAT)
    assertTrue(peq.isActive)

    val input = DspTestHelpers.generateSineFloat(48_000, 200.0, 0.25, amplitude = 0.2, channelCount = 1)

    // Flat/disabled -> bit-exact pass-through
    val bypassed = DspTestHelpers.processPcmFloat(peq, input, chunkFrames = 512, channelCount = 1)
    assertArrayEquals(input, bypassed, 0f)

    // Enable PEQ with -6 dB preamp and +12 dB @ 200 Hz peaking -> net ~+6 dB (2x RMS)
    peq.updateState(
      ParametricEqState(
        enabled = true,
        activeProfileId = "test",
        preampDb = -6f,
        bands = listOf(
          PeqBand(enabled = true, type = BiquadFilterType.PEAKING, frequencyHz = 200.0, gainDb = 12f, q = 1.414),
        ),
      ),
    )
    peq.flush(AudioProcessor.StreamMetadata.DEFAULT)
    val boosted = DspTestHelpers.processPcmFloat(peq, input, chunkFrames = 512, channelCount = 1)
    val inRms = DspTestHelpers.rmsFloat(input, startFrame = 4_800)
    val outRms = DspTestHelpers.rmsFloat(boosted, startFrame = 4_800)
    assertEquals(2.0, outRms / inRms, 0.12)

    // A/B True Bypass passes input bit-exact without reconfiguring
    peq.abTrueBypass = true
    val abOut = DspTestHelpers.processPcmFloat(peq, input, chunkFrames = 512, channelCount = 1)
    assertArrayEquals(input, abOut, 0f)

    // Bit-perfect bypass deactivates processor on configure
    peq.bitPerfectBypass = true
    peq.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT))
    assertFalse(peq.isActive)
  }
}
