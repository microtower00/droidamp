package com.droidamp.player.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.UsbDacRouteStatus
import com.droidamp.player.audio.service.AudioOutputDeviceInfo
import com.droidamp.player.domain.model.Bs2bPreset
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.OutputDitherMode
import com.droidamp.player.domain.model.UsbDacOutputMode
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.BeveledLedToggleButton
import com.droidamp.player.ui.components.ChassisTitleBar
import com.droidamp.player.ui.components.HardwarePanel
import com.droidamp.player.ui.components.HardwareText
import com.droidamp.player.ui.components.RecessedWell
import com.droidamp.player.ui.components.SliderTrackStyle
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun AudiophileSettingsScreen(
  dspSettings: DspSettings,
  parametricEqState: ParametricEqState,
  activeOutputDevice: AudioOutputDeviceInfo,
  usbDacRouteStatus: UsbDacRouteStatus,
  onSetLimiterEnabled: (Boolean) -> Unit,
  onSetOutputDitherMode: (OutputDitherMode) -> Unit,
  onSetAbTrueBypassEnabled: (Boolean) -> Unit,
  onSetAbBypassLoudnessMatched: (Boolean) -> Unit,
  onSetBs2bPreset: (Bs2bPreset) -> Unit,
  onSetBs2bCustomParameters: (Int, Float) -> Unit,
  onSetBs2bHeadphonesOnly: (Boolean) -> Unit,
  onSetUsbDacOutputMode: (UsbDacOutputMode) -> Unit,
  onOpenParametricEq: () -> Unit,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val skin = LocalDroidAmpSkin.current
  var showBitPerfectConfirmDialog by remember { mutableStateOf(false) }

  SettingsSubScreenScaffold(
    title = "AUDIOPHILE & DSP",
    onBack = onBack,
    modifier = modifier,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxSize()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 8.dp, vertical = 6.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      SettingsSectionHeader(title = "OUTPUT PIPELINE")
      SettingsCardWell {
        if (AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE) {
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            HardwareText(
              text = "INTERNAL ENGINE: 32-BIT FLOAT DSP BUS",
              color = skin.vfd.phosphorPrimary,
            )
            Text(
              text = "Prevents intermediate clipping across ReplayGain, EQ, and PEQ before output limiting.",
              style = skin.typography.microLabel,
              color = skin.chassis.labelMuted,
            )
          }
        }

        if (AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER) {
          if (AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE) SettingsDivider()
          SettingsToggleRow(
            title = "Soft-Knee Lookahead Limiter",
            subtitle = "Smooth 2.5 ms ceiling at -0.1 dBFS; OFF preserves classic Winamp hard clipping.",
            checked = dspSettings.limiterEnabled,
            onCheckedChange = onSetLimiterEnabled,
          )
        }

        if (AudiophileFeatureFlags.ENABLE_OUTPUT_DITHER) {
          SettingsDivider()
          SettingsSegmentedRow(
            title = "Output Dither & Shaping",
            subtitle = "Applies triangular PDF dither when quantizing 32-bit float audio down to 16-bit PCM.",
            options =
              listOf(
                SegmentedOption(OutputDitherMode.OFF, "Off", isOg = true),
                SegmentedOption(OutputDitherMode.AUTO_TPDF, "Auto TPDF"),
                SegmentedOption(OutputDitherMode.TPDF_NOISE_SHAPED, "Shaped"),
              ),
            selected = dspSettings.outputDitherMode,
            onSelect = onSetOutputDitherMode,
          )
        }

        if (AudiophileFeatureFlags.ENABLE_SIGNAL_PATH_INSPECTOR) {
          SettingsDivider()
          SettingsToggleRow(
            title = "A/B True Bypass",
            subtitle = "Instantly bypasses 10-Band EQ, PEQ, Crossfeed, and Limiter for clean reference comparison.",
            checked = dspSettings.abTrueBypassEnabled,
            onCheckedChange = onSetAbTrueBypassEnabled,
          )
          SettingsToggleRow(
            title = "Level-Matched A/B",
            subtitle = "Preserves ReplayGain and net preamp loudness when A/B Bypass is toggled.",
            checked = dspSettings.abBypassLoudnessMatched,
            onCheckedChange = onSetAbBypassLoudnessMatched,
          )
        }
      }

      if (AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ) {
        SettingsSectionHeader(title = "PARAMETRIC EQ & PROFILES")
        SettingsCardWell {
          val activeBands = parametricEqState.bands.count { it.enabled }
          val peqSummary =
            if (parametricEqState.enabled) {
              "ON · $activeBands active bands · Preamp ${String.format(Locale.US, "%+.1f", parametricEqState.preampDb)} dB"
            } else {
              "OFF · ${parametricEqState.bands.size} bands configured"
            }
          SettingsNavRow(
            title = "24-Band Parametric EQ & AutoEQ",
            valueSummary = peqSummary,
            onClick = onOpenParametricEq,
          )
        }
      }

      if (AudiophileFeatureFlags.ENABLE_BS2B_CROSSFEED) {
        SettingsSectionHeader(title = "HEADPHONE CROSSFEED (BS2B)")
        SettingsCardWell {
          Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
              text = "CROSSFEED PRESET",
              style = skin.typography.buttonLabel,
              color = skin.chassis.labelText,
            )
            Text(
              text = "Reduces in-head fatigue on headphones while keeping correlated mono bass at 0.0 dB unity.",
              style = skin.typography.microLabel,
              color = skin.chassis.labelMuted,
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              listOf(Bs2bPreset.OFF, Bs2bPreset.SUBTLE, Bs2bPreset.CHU_MOY).forEach { preset ->
                BeveledLedToggleButton(
                  label = preset.displayName,
                  checked = dspSettings.bs2bPreset == preset,
                  onClick = { onSetBs2bPreset(preset) },
                  compact = true,
                  enablePressHaptic = true,
                  modifier = Modifier.weight(1f).height(28.dp),
                )
              }
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              listOf(Bs2bPreset.JAN_MEIER, Bs2bPreset.CUSTOM).forEach { preset ->
                BeveledLedToggleButton(
                  label = preset.displayName,
                  checked = dspSettings.bs2bPreset == preset,
                  onClick = { onSetBs2bPreset(preset) },
                  compact = true,
                  enablePressHaptic = true,
                  modifier = Modifier.weight(1f).height(28.dp),
                )
              }
            }
          }

          if (dspSettings.bs2bPreset == Bs2bPreset.CUSTOM) {
            SettingsDivider()
            val normCut =
              ((dspSettings.bs2bCustomCutoffHz - DspSettings.MIN_BS2B_CUTOFF_HZ).toFloat() /
                (DspSettings.MAX_BS2B_CUTOFF_HZ - DspSettings.MIN_BS2B_CUTOFF_HZ).toFloat()).coerceIn(0f, 1f)
            SettingsSliderRow(
              title = "Crossfeed Cutoff",
              valueLabel = "${dspSettings.bs2bCustomCutoffHz} Hz",
              value0To1 = normCut,
              trackStyle = SliderTrackStyle.INTENSITY_RAMP,
              stepCount = 34,
              hapticOnDetent = true,
              onDoubleTap = {
                onSetBs2bCustomParameters(DspSettings.DEFAULT_BS2B_CUTOFF_HZ, dspSettings.bs2bCustomFeedDb)
              },
              onValueChange = { frac ->
                val hz =
                  DspSettings.MIN_BS2B_CUTOFF_HZ +
                    (((frac * (DspSettings.MAX_BS2B_CUTOFF_HZ - DspSettings.MIN_BS2B_CUTOFF_HZ)) / 50f).roundToInt() * 50)
                onSetBs2bCustomParameters(hz, dspSettings.bs2bCustomFeedDb)
              },
            )
            val normFeed =
              ((dspSettings.bs2bCustomFeedDb - DspSettings.MIN_BS2B_FEED_DB) /
                (DspSettings.MAX_BS2B_FEED_DB - DspSettings.MIN_BS2B_FEED_DB)).coerceIn(0f, 1f)
            SettingsSliderRow(
              title = "Crossfeed Attenuation",
              valueLabel = String.format(Locale.US, "%.1f dB", dspSettings.bs2bCustomFeedDb),
              value0To1 = normFeed,
              trackStyle = SliderTrackStyle.INTENSITY_RAMP,
              stepCount = 28,
              hapticOnDetent = true,
              onDoubleTap = {
                onSetBs2bCustomParameters(dspSettings.bs2bCustomCutoffHz, DspSettings.DEFAULT_BS2B_FEED_DB)
              },
              onValueChange = { frac ->
                val db =
                  DspSettings.MIN_BS2B_FEED_DB +
                    (((frac * (DspSettings.MAX_BS2B_FEED_DB - DspSettings.MIN_BS2B_FEED_DB)) * 2f).roundToInt() / 2f)
                onSetBs2bCustomParameters(dspSettings.bs2bCustomCutoffHz, db)
              },
            )
          }

          SettingsDivider()
          SettingsToggleRow(
            title = "Headphones / USB DAC Only",
            subtitle = "Auto-bypassed on Phone Speaker · Active output: ${activeOutputDevice.displayName}",
            checked = dspSettings.bs2bHeadphonesOnly,
            onCheckedChange = onSetBs2bHeadphonesOnly,
          )
        }
      }

      if (AudiophileFeatureFlags.ENABLE_USB_BIT_PERFECT) {
        SettingsSectionHeader(title = "USB DAC OUTPUT (ANDROID 14+)")
        SettingsCardWell {
          SettingsSegmentedRow(
            title = "USB Mixer Mode",
            subtitle = "Native DSP avoids OS 48 kHz resampling while keeping EQ/PEQ active; Bit-Perfect bypasses all software DSP.",
            options =
              listOf(
                SegmentedOption(UsbDacOutputMode.STANDARD, "Standard"),
                SegmentedOption(UsbDacOutputMode.NATIVE_RATE_DSP, "Native DSP"),
                SegmentedOption(UsbDacOutputMode.BIT_PERFECT_USB, "Bit-Perfect"),
              ),
            selected = dspSettings.usbDacOutputMode,
            onSelect = { requested ->
              if (requested == UsbDacOutputMode.BIT_PERFECT_USB &&
                dspSettings.usbDacOutputMode != UsbDacOutputMode.BIT_PERFECT_USB
              ) {
                showBitPerfectConfirmDialog = true
              } else {
                onSetUsbDacOutputMode(requested)
              }
            },
          )
          SettingsDivider()
          RecessedWell(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
          ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
              val dacTitle =
                if (usbDacRouteStatus.isUsbDacConnected) {
                  "DAC: ${usbDacRouteStatus.deviceName.uppercase()} [${usbDacRouteStatus.activeMode.name}]"
                } else {
                  "NO USB DAC CONNECTED (APPLIES WHEN PLUGGED)"
                }
              Text(
                text = dacTitle,
                style = skin.typography.vfdInfo,
                color = if (usbDacRouteStatus.isBitPerfectActive) skin.vfd.phosphorBright else skin.vfd.phosphorPrimary,
              )
              if (usbDacRouteStatus.supportedSampleRatesHz.isNotEmpty()) {
                val ratesText =
                  usbDacRouteStatus.supportedSampleRatesHz.joinToString(", ") { hz ->
                    if (hz % 1000 == 0) "${hz / 1000}k" else String.format(Locale.US, "%.1fk", hz / 1000.0)
                  }
                Text(
                  text = "RATES: $ratesText",
                  style = skin.typography.microLabel,
                  color = skin.vfd.phosphorDim,
                )
              }
              if (usbDacRouteStatus.isVolumeFixed) {
                Text(
                  text = "WARNING: FIXED DIGITAL OUTPUT VOLUME DETECTED",
                  style = skin.typography.microLabel,
                  color = skin.vfd.ledAmber,
                )
              }
            }
          }
        }
      }
    }
  }

  if (showBitPerfectConfirmDialog) {
    Dialog(onDismissRequest = { showBitPerfectConfirmDialog = false }) {
      HardwarePanel(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
          ChassisTitleBar(title = "EAR-SAFETY WARNING // BIT-PERFECT USB")
          Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            RecessedWell(
              modifier = Modifier.fillMaxWidth(),
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
              Text(
                text =
                  "Bit-Perfect USB bypasses DroidAmp's software volume, ReplayGain, EQ, PEQ, Crossfeed, and Limiter to stream raw 0 dBFS digital audio directly to compatible Android 14+ USB DACs.\n\nLower your external DAC/amp volume before confirming.",
                style = skin.typography.microLabel,
                color = skin.vfd.ledAmber,
              )
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              BeveledButton(
                label = "CANCEL",
                onClick = { showBitPerfectConfirmDialog = false },
                modifier = Modifier.weight(1f).height(28.dp),
              )
              BeveledButton(
                label = "ENABLE BIT-PERFECT",
                onClick = {
                  showBitPerfectConfirmDialog = false
                  onSetUsbDacOutputMode(UsbDacOutputMode.BIT_PERFECT_USB)
                },
                modifier = Modifier.weight(1f).height(28.dp),
              )
            }
          }
        }
      }
    }
  }
}
