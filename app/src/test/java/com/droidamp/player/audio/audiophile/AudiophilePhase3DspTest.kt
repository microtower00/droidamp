package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.audio.dsp.ReplayGainProcessor
import com.droidamp.player.audio.service.DspPreferencesStore
import com.droidamp.player.domain.model.Bs2bPreset
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.OutputDitherMode
import com.droidamp.player.domain.model.ReplayGainMode
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.math.pow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class AudiophilePhase3DspTest {

  @Test
  fun replayGainUntaggedPreampPreventClippingAndAbBypassBehaveAccurately() {
    val processor = ReplayGainProcessor().apply {
      configure(AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
      flush(StreamMetadata.DEFAULT)
    }

    // Untagged track receives -4.0 dB default untagged attenuation
    processor.setTrackMetadata(ReplayGainMetadata.EMPTY)
    processor.setConfig(
      mode = ReplayGainMode.TRACK,
      preampDb = 3.0f,
      untaggedPreampDb = -4.0f,
      preventClipping = true,
    )
    assertEquals(10.0.pow(-4.0 / 20.0).toFloat(), processor.currentEffectiveGain(), 1e-4f)

    // Tagged track with +3.0 dB gain & peak 0.90 -> capped at 1/0.90 = 1.111 when preventClipping=true, uncapped (~1.4125) when false
    processor.setTrackMetadata(ReplayGainMetadata(trackGainDb = 3.0f, trackPeak = 0.90f))
    processor.setConfig(
      mode = ReplayGainMode.TRACK,
      preampDb = 0f,
      untaggedPreampDb = -4.0f,
      preventClipping = true,
    )
    assertEquals(1.0f / 0.90f, processor.currentEffectiveGain(), 1e-4f)

    processor.setConfig(
      mode = ReplayGainMode.TRACK,
      preampDb = 0f,
      untaggedPreampDb = -4.0f,
      preventClipping = false,
    )
    assertEquals(10.0.pow(3.0 / 20.0).toFloat(), processor.currentEffectiveGain(), 1e-4f)

    // Loudness-matched A/B true bypass keeps RG gain active; unmatched resets to 1.0f
    processor.setBypassState(abTrueBypass = true, abBypassLoudnessMatched = true)
    assertTrue(processor.currentEffectiveGain() > 1.2f)

    processor.setBypassState(abTrueBypass = true, abBypassLoudnessMatched = false)
    assertEquals(1.0f, processor.currentEffectiveGain(), 1e-6f)
  }

  @Test
  fun dspSettingsPhase3SanitizationAndDefaultsArePreserved() {
    val defaults = DspSettings()
    assertEquals(-4.0f, defaults.replayGainUntaggedPreampDb, 1e-4f)
    assertTrue(defaults.replayGainPreventClipping)
    assertTrue(defaults.smartQueueLoudnessScanEnabled)
    assertEquals(Bs2bPreset.OFF, defaults.bs2bPreset)
    assertEquals(700, defaults.bs2bCustomCutoffHz)
    assertEquals(4.5f, defaults.bs2bCustomFeedDb, 1e-4f)
    assertTrue(defaults.bs2bHeadphonesOnly)

    val outOfRange =
      DspSettings(
        replayGainUntaggedPreampDb = -99f,
        bs2bCustomCutoffHz = 50,
        bs2bCustomFeedDb = Float.NaN,
      ).sanitized()
    assertEquals(DspSettings.MIN_UNTAGGED_PREAMP_DB, outOfRange.replayGainUntaggedPreampDb, 1e-4f)
    assertEquals(DspSettings.MIN_BS2B_CUTOFF_HZ, outOfRange.bs2bCustomCutoffHz)
    assertEquals(DspSettings.DEFAULT_BS2B_FEED_DB, outOfRange.bs2bCustomFeedDb, 1e-4f)
  }

  @Test
  fun dspPreferencesStorePersistsPhase3Bs2bAndReplayGainPrecisionSettings() = runTest {
    val dir: File = createTempDirectory("phase3-prefs-test").toFile()
    try {
      val ds = PreferenceDataStoreFactory.create(scope = this) { File(dir, "test.preferences_pb") }
      val store = DspPreferencesStore(ds)
      val expected =
        DspSettings(
          gaplessEnabled = true,
          crossfadeSeconds = 6,
          replayGainMode = ReplayGainMode.ALBUM,
          replayGainPreampDb = 2.5f,
          replayGainUntaggedPreampDb = -6.0f,
          replayGainPreventClipping = false,
          smartQueueLoudnessScanEnabled = false,
          limiterEnabled = true,
          outputDitherMode = OutputDitherMode.TPDF_NOISE_SHAPED,
          bs2bPreset = Bs2bPreset.CUSTOM,
          bs2bCustomCutoffHz = 820,
          bs2bCustomFeedDb = 6.5f,
          bs2bHeadphonesOnly = false,
        )
      store.saveDspSettings(expected)
      val loaded = store.loadSnapshot().dspSettings
      assertEquals(expected.replayGainUntaggedPreampDb, loaded.replayGainUntaggedPreampDb, 1e-4f)
      assertFalse(loaded.replayGainPreventClipping)
      assertFalse(loaded.smartQueueLoudnessScanEnabled)
      assertEquals(Bs2bPreset.CUSTOM, loaded.bs2bPreset)
      assertEquals(820, loaded.bs2bCustomCutoffHz)
      assertEquals(6.5f, loaded.bs2bCustomFeedDb, 1e-4f)
      assertFalse(loaded.bs2bHeadphonesOnly)
    } finally {
      dir.deleteRecursively()
    }
  }
}
