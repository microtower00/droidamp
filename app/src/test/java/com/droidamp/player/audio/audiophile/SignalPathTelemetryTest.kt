package com.droidamp.player.audio.audiophile

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import com.droidamp.player.audio.dsp.BiquadFilterType
import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.audio.service.AudioOutputDeviceInfo
import com.droidamp.player.audio.service.AudioOutputDeviceType
import com.droidamp.player.audio.service.DroidAmpDspChain
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.Bs2bPreset
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.OutputDitherMode
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.domain.model.UsbDacOutputMode
import com.droidamp.player.storage.AudioMetadataExtractor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class SignalPathTelemetryTest {

  @Test
  fun formatsFractionalSampleRatesAndCodecLabelsAccurately() {
    val t441 = AudioTrack("1", "file:///1.flac", "A", "B", "", "1.flac", "/", 120_000L, 1024, 44_100, bitDepth = 24, codecLabel = "FLAC")
    val t882 = t441.copy(sampleRateHz = 88_200)
    val t96 = t441.copy(sampleRateHz = 96_000)
    val tZero = t441.copy(sampleRateHz = 0)

    assertEquals("44.1", t441.sampleRateKhzDisplay)
    assertEquals("88.2", t882.sampleRateKhzDisplay)
    assertEquals("96", t96.sampleRateKhzDisplay)
    assertEquals("--", tZero.sampleRateKhzDisplay)
    assertEquals("FLAC", AudioMetadataExtractor.normalizeCodecLabel("audio/flac"))
    assertEquals("OPUS", AudioMetadataExtractor.normalizeCodecLabel("audio/opus"))
    assertEquals("MP3", AudioMetadataExtractor.normalizeCodecLabel("audio/mpeg"))
  }

  @Test
  fun buildsThreeHopSnapshotForActiveDspAbBypassAndBitPerfectUsbModes() {
    val track = AudioTrack("1", "u", "Title", "Artist", "Album", "a.flac", "/m", 180_000L, 1411, 44_100, bitDepth = 24, codecLabel = "FLAC")
    val usbDev = AudioOutputDeviceInfo("usb_dac:qudelix", "Qudelix-5K", AudioOutputDeviceType.USB_DAC, isHeadphoneOrUsbDac = true)

    val activeSnap = SignalPathTelemetry.buildSnapshot(
      track = track,
      dspSettings = DspSettings(
        replayGainMode = ReplayGainMode.ALBUM,
        bs2bPreset = Bs2bPreset.CHU_MOY,
        limiterEnabled = true,
        outputDitherMode = OutputDitherMode.TPDF_NOISE_SHAPED,
      ),
      equalizerState = EqualizerState(enabled = true),
      parametricEqState = ParametricEqState(enabled = true, bands = listOf(PeqBand())),
      outputDevice = usbDev,
      usbDacRouteStatus = UsbDacRouteStatus(
        isUsbDacConnected = true,
        deviceName = "Qudelix-5K",
        activeMode = UsbDacOutputMode.NATIVE_RATE_DSP,
        activeSampleRateHz = 44_100,
      ),
    )
    assertTrue(activeSnap.sourceSummary.contains("24-BIT"))
    assertTrue(activeSnap.sourceSummary.contains("44.1 KHZ"))
    assertTrue(activeSnap.dspStages.contains("PEQ:1B"))
    assertTrue(activeSnap.dspStages.contains("10-BAND EQ"))
    assertTrue(activeSnap.dspStages.contains("BS2B:CHU MOY"))
    assertTrue(activeSnap.dspStages.contains("LIMITER"))
    assertTrue(activeSnap.outputSummary.contains("NATIVE RATE @ 44.1 KHZ"))

    val bitPerfectSnap = SignalPathTelemetry.buildSnapshot(
      track = track,
      dspSettings = DspSettings(usbDacOutputMode = UsbDacOutputMode.BIT_PERFECT_USB),
      equalizerState = EqualizerState(enabled = true),
      parametricEqState = ParametricEqState(enabled = true, bands = listOf(PeqBand())),
      outputDevice = usbDev,
      usbDacRouteStatus = UsbDacRouteStatus(
        isUsbDacConnected = true,
        deviceName = "Qudelix-5K",
        activeMode = UsbDacOutputMode.BIT_PERFECT_USB,
        activeSampleRateHz = 44_100,
        isBitPerfectActive = true,
        isVolumeFixed = true,
      ),
    )
    assertTrue(bitPerfectSnap.isBitPerfectActive)
    assertTrue(bitPerfectSnap.isVolumeFixed)
    assertTrue(bitPerfectSnap.dspStages.isEmpty())
    assertTrue(bitPerfectSnap.outputSummary.contains("BIT-PERFECT"))
  }

  @Test
  fun loudnessMatchedAbBypassMaintainsMatchedLevelAndDisablesColoration() {
    val chain = DroidAmpDspChain()
    chain.setVolume(PlaybackState.MAX_VOLUME)
    chain.setReplayGainMetadata(ReplayGainMetadata(trackGainDb = -3.0f, trackPeak = 0.8f))
    chain.applyEqualizerState(EqualizerState(enabled = true, preampDb = -4.0f, bandsDb = List(10) { if (it == 0) 6f else 0f }))
    chain.applyParametricEqState(
      ParametricEqState(
        enabled = true,
        preampDb = -2.0f,
        bands = listOf(PeqBand(type = BiquadFilterType.PEAKING, frequencyHz = 1000.0, gainDb = 4f, q = 1.4)),
      ),
    )
    chain.applyDspSettings(
      DspSettings(
        replayGainMode = ReplayGainMode.TRACK,
        abTrueBypassEnabled = true,
        abBypassLoudnessMatched = true,
      ),
    )

    assertTrue(chain.eqProcessor.abTrueBypass)
    assertTrue(chain.parametricEqProcessor.abTrueBypass)
    assertFalse(chain.bs2bCrossfeedProcessor.isEffectivelyEngaged())

    // Configure VolumeBalanceProcessor and feed a full-scale 0.5 sine -> expect -3.0 dB (RG) + -6.0 dB (eqPre+peqPre) = -9.0 dB total
    val rgFmt = chain.replayGainProcessor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
    chain.replayGainProcessor.flush(StreamMetadata.DEFAULT)
    val volFmt = chain.volumeBalanceProcessor.configure(rgFmt)
    chain.volumeBalanceProcessor.flush(StreamMetadata.DEFAULT)
    assertEquals(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT), volFmt)

    val frames = 1024
    val buf = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    for (f in 0 until frames) {
      val s = (0.5 * sin(2.0 * PI * 440.0 * f / 48_000)).toFloat()
      buf.putFloat(s)
      buf.putFloat(s)
    }
    buf.flip()
    chain.replayGainProcessor.queueInput(buf)
    chain.volumeBalanceProcessor.queueInput(chain.replayGainProcessor.output)
    val out = chain.volumeBalanceProcessor.output
    var sumSq = 0.0
    var count = 0
    while (out.remaining() >= 4) {
      val v = out.getFloat().toDouble()
      sumSq += v * v
      count++
    }
    val actualRms = sqrt(sumSq / count)
    val inputRms = 0.5 / sqrt(2.0)
    val expectedGain = 10.0.pow(-9.0 / 20.0)
    assertEquals(inputRms * expectedGain, actualRms, 0.01)

    // Disabling loudness match returns both RG & VolumeBalance to 0 dB unity
    chain.applyDspSettings(
      DspSettings(
        replayGainMode = ReplayGainMode.TRACK,
        abTrueBypassEnabled = true,
        abBypassLoudnessMatched = false,
      ),
    )
    assertEquals(1.0f, chain.replayGainProcessor.currentEffectiveGain(), 1e-6f)
  }
}
