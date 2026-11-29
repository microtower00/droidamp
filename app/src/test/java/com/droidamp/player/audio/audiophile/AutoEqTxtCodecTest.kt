package com.droidamp.player.audio.audiophile

import com.droidamp.player.audio.dsp.BiquadFilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoEqTxtCodecTest {

  @Test
  fun parse_realOratory1990Hd650AndAutoHeadroom() {
    val sample =
      """
      # Oratory1990 Harman Target for Sennheiser HD 650
      Preamp: -9.3 dB
      Filter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.71
      Filter 2: ON PK Fc 235 Hz Gain -3.8 dB Q 1.20
      Filter 3: ON PK Fc 1480 Hz Gain -1.9 dB Q 2.40
      Filter 4: OFF PK Fc 3000 Hz Gain 4.0 dB Q 1.00
      Filter 5: ON HSC Fc 7500 Hz Gain 2.3 dB Q 0.71
      """.trimIndent()

    assertTrue(AutoEqTxtCodec.looksLikeAutoEqTxt(sample))
    val profile = AutoEqTxtCodec.parse(sample, "Sennheiser HD 650")
    assertNotNull(profile)
    profile!!
    assertEquals("Sennheiser HD 650", profile.name)
    assertEquals(-9.3f, profile.preampDb, 0.01f)
    assertEquals(5, profile.bands.size)

    assertEquals(BiquadFilterType.LOW_SHELF, profile.bands[0].type)
    assertTrue(profile.bands[0].enabled)
    assertEquals(105.0, profile.bands[0].frequencyHz, 0.01)
    assertEquals(5.5f, profile.bands[0].gainDb, 0.01f)
    assertEquals(0.71, profile.bands[0].q, 0.01)

    assertFalse(profile.bands[3].enabled)

    // Encode -> re-parse round trip preserves structure cleanly
    val reEncoded = AutoEqTxtCodec.encode(profile)
    val reparsed = AutoEqTxtCodec.parse(reEncoded, profile.name)
    assertEquals(profile.bands.size, reparsed?.bands?.size)
  }

  @Test
  fun parse_missingPreampComputesSafeNegativeHeadroomAndRejectsMalformedText() {
    val noPreamp =
      """
      \uFEFFFilter: ON PK Fc 60,0 Hz Gain +8,5 dB Q 1,41
      Filter: ON PK Fc 120 Hz Gain +3.0 dB Q 1.00
      """.trimIndent().replace("\\uFEFF", "\uFEFF")

    val parsed = AutoEqTxtCodec.parse(noPreamp, "Bass Boost")
    assertNotNull(parsed)
    parsed!!
    assertTrue("Missing Preamp must auto-compute <= -8.5 dB headroom, got ${parsed.preampDb}", parsed.preampDb <= -8.5f)
    assertEquals(2, parsed.bands.size)
    assertEquals(60.0, parsed.bands[0].frequencyHz, 0.01)

    // Garbage / non-APO text returns null and does not sniff as AutoEqTxt
    val garbage = "random lyrics\nno valid filters here\nFilter X: BROKEN TOKEN\n"
    assertFalse(AutoEqTxtCodec.looksLikeAutoEqTxt(garbage))
    assertNull(AutoEqTxtCodec.parse(garbage, "Bad"))
  }
}
