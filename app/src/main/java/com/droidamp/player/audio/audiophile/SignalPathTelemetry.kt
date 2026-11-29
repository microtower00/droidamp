package com.droidamp.player.audio.audiophile

import com.droidamp.player.audio.service.AudioOutputDeviceInfo
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.Bs2bPreset
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.OutputDitherMode
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.domain.model.UsbDacOutputMode

data class SignalPathSnapshot(
  val sourceSummary: String = "NO TRACK LOADED",
  val dspStages: List<String> = emptyList(),
  val dspBusSummary: String = "32-BIT FLOAT INTERNAL BUS",
  val outputSummary: String = "PHONE SPEAKER",
  val isAbBypassActive: Boolean = false,
  val isAbLoudnessMatched: Boolean = true,
  val isBitPerfectActive: Boolean = false,
  val isVolumeFixed: Boolean = false,
)

object SignalPathTelemetry {

  fun buildSnapshot(
    track: AudioTrack?,
    dspSettings: DspSettings,
    equalizerState: EqualizerState,
    parametricEqState: ParametricEqState,
    outputDevice: AudioOutputDeviceInfo,
    usbDacRouteStatus: UsbDacRouteStatus,
  ): SignalPathSnapshot {
    val sourceSummary =
      if (track == null) {
        "NO TRACK LOADED"
      } else {
        val parts = ArrayList<String>(4)
        if (track.codecLabel.isNotBlank()) parts += track.codecLabel
        if (track.bitDepth > 0) parts += "${track.bitDepth}-BIT"
        if (track.sampleRateHz > 0) parts += "${track.sampleRateKhzDisplay} KHZ"
        if (track.bitrateKbps > 0) parts += "${track.bitrateKbps} KBPS"
        parts.joinToString(" • ").ifEmpty { "PCM STREAM" }
      }

    val bitPerfect = usbDacRouteStatus.isBitPerfectActive && AudiophileFeatureFlags.ENABLE_USB_BIT_PERFECT
    val abBypass = dspSettings.abTrueBypassEnabled && !bitPerfect

    val stages = ArrayList<String>()
    val busSummary: String
    if (bitPerfect) {
      busSummary = "BIT-PERFECT DIRECT PCM (DSP BYPASSED)"
    } else {
      busSummary =
        when (dspSettings.outputDitherMode) {
          OutputDitherMode.OFF -> "32-BIT FLOAT BUS -> NO DITHER"
          OutputDitherMode.AUTO_TPDF -> "32-BIT FLOAT BUS -> AUTO TPDF"
          OutputDitherMode.TPDF_NOISE_SHAPED -> "32-BIT FLOAT BUS -> SHAPED TPDF"
        }

      if (dspSettings.replayGainMode != ReplayGainMode.OFF &&
        (!abBypass || dspSettings.abBypassLoudnessMatched)
      ) {
        stages += "RG:${dspSettings.replayGainMode.name}"
      }
      if (!abBypass) {
        if (AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ && parametricEqState.enabled && parametricEqState.bands.any { it.enabled }) {
          val activeCount = parametricEqState.bands.count { it.enabled }
          stages += "PEQ:${activeCount}B"
        }
        if (equalizerState.enabled) {
          stages += "10-BAND EQ"
        }
        if (AudiophileFeatureFlags.ENABLE_BS2B_CROSSFEED &&
          dspSettings.bs2bPreset != Bs2bPreset.OFF &&
          (!dspSettings.bs2bHeadphonesOnly || outputDevice.isHeadphoneOrUsbDac)
        ) {
          stages += "BS2B:${dspSettings.bs2bPreset.displayName.uppercase()}"
        }
        if (AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER && dspSettings.limiterEnabled) {
          stages += "LIMITER"
        }
      } else {
        stages += if (dspSettings.abBypassLoudnessMatched) "A/B BYPASS (LEVEL MATCHED)" else "A/B TRUE BYPASS"
      }
    }

    val outputSummary =
      if (usbDacRouteStatus.isUsbDacConnected) {
        val modeTag =
          when (usbDacRouteStatus.activeMode) {
            UsbDacOutputMode.BIT_PERFECT_USB -> "BIT-PERFECT"
            UsbDacOutputMode.NATIVE_RATE_DSP -> "NATIVE RATE"
            UsbDacOutputMode.STANDARD -> "OS MIXER"
          }
        val rateTag =
          if (usbDacRouteStatus.activeSampleRateHz > 0) {
            val khz =
              if (usbDacRouteStatus.activeSampleRateHz % 1000 == 0) {
                "${usbDacRouteStatus.activeSampleRateHz / 1000}"
              } else {
                String.format(java.util.Locale.US, "%.1f", usbDacRouteStatus.activeSampleRateHz / 1000.0)
              }
            " @ ${khz} KHZ"
          } else {
            ""
          }
        "${usbDacRouteStatus.deviceName.uppercase()} [$modeTag$rateTag]"
      } else {
        outputDevice.displayName.uppercase()
      }

    return SignalPathSnapshot(
      sourceSummary = sourceSummary,
      dspStages = stages,
      dspBusSummary = busSummary,
      outputSummary = outputSummary,
      isAbBypassActive = abBypass,
      isAbLoudnessMatched = dspSettings.abBypassLoudnessMatched,
      isBitPerfectActive = bitPerfect,
      isVolumeFixed = usbDacRouteStatus.isVolumeFixed,
    )
  }
}
