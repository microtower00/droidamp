package com.droidamp.player.audio.audiophile

import android.media.AudioFormat
import com.droidamp.player.domain.model.UsbDacOutputMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbDacAudioRouterTest {

  private val sampleCandidates =
    listOf(
      UsbDacMixerCandidate(48_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT, isBitPerfect = false),
      UsbDacMixerCandidate(96_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT, isBitPerfect = false),
      UsbDacMixerCandidate(44_100, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_24BIT_PACKED, isBitPerfect = true),
      UsbDacMixerCandidate(96_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_24BIT_PACKED, isBitPerfect = true),
    )

  @Test
  fun nativeRateDspSelectsMatchingOrHigherNonBitPerfectMixerRate() {
    val exact96 = UsbDacMixerPolicy.selectBestCandidate(UsbDacOutputMode.NATIVE_RATE_DSP, 96_000, sampleCandidates)
    assertNotNull(exact96)
    assertFalse(exact96!!.isBitPerfect)
    assertEquals(96_000, exact96.sampleRateHz)

    // 44.1 kHz track picks next higher non-bit-perfect rate (48 kHz) when 44.1 non-BP isn't offered.
    val nearestUp = UsbDacMixerPolicy.selectBestCandidate(UsbDacOutputMode.NATIVE_RATE_DSP, 44_100, sampleCandidates)
    assertEquals(48_000, nearestUp!!.sampleRateHz)
    assertFalse(nearestUp.isBitPerfect)
  }

  @Test
  fun bitPerfectUsbPrefersExactSampleRateBitPerfectCandidateWhenFlagEnabled() {
    val bp441 = UsbDacMixerPolicy.selectBestCandidate(
      mode = UsbDacOutputMode.BIT_PERFECT_USB,
      desiredSampleRateHz = 44_100,
      candidates = sampleCandidates,
      enableUsbBitPerfectFlag = true,
    )
    assertNotNull(bp441)
    assertTrue(bp441!!.isBitPerfect)
    assertEquals(44_100, bp441.sampleRateHz)

    val bpDisabledFlag = UsbDacMixerPolicy.selectBestCandidate(
      mode = UsbDacOutputMode.BIT_PERFECT_USB,
      desiredSampleRateHz = 44_100,
      candidates = sampleCandidates,
      enableUsbBitPerfectFlag = false,
    )
    assertFalse(bpDisabledFlag!!.isBitPerfect)

    assertNull(UsbDacMixerPolicy.selectBestCandidate(UsbDacOutputMode.STANDARD, 96_000, sampleCandidates))
  }
}
