package com.droidamp.player.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags
import com.droidamp.player.audio.audiophile.DeviceAudioBinding
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.PeqBand
import com.droidamp.player.audio.audiophile.PeqProfile
import com.droidamp.player.audio.dsp.BiquadFilter
import com.droidamp.player.audio.dsp.BiquadFilterType
import com.droidamp.player.audio.service.AudioOutputDeviceInfo
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.BeveledLedToggleButton
import com.droidamp.player.ui.components.HardwareText
import com.droidamp.player.ui.components.RecessedWell
import com.droidamp.player.ui.components.SliderTrackStyle
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

@Composable
fun ParametricEqSettingsScreen(
  parametricEqState: ParametricEqState,
  peqProfiles: List<PeqProfile>,
  deviceBindings: List<DeviceAudioBinding>,
  activeOutputDevice: AudioOutputDeviceInfo,
  onSetPeqEnabled: (Boolean) -> Unit,
  onSetPeqPreampDb: (Float) -> Unit,
  onApplyAutoHeadroom: () -> Unit,
  onUpdateBands: (List<PeqBand>) -> Unit,
  onApplyProfile: (PeqProfile) -> Unit,
  onDeleteProfile: (String) -> Unit,
  onImportAutoEqTxt: () -> Unit,
  onBindCurrentDevice: () -> Unit,
  onDeleteDeviceBinding: (String) -> Unit,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val skin = LocalDroidAmpSkin.current
  var pendingDeleteProfile by remember { mutableStateOf<PeqProfile?>(null) }
  var pendingUnbindDevice by remember { mutableStateOf<DeviceAudioBinding?>(null) }

  SettingsSubScreenScaffold(
    title = "PARAMETRIC EQ (${parametricEqState.bands.size}/${PeqProfile.MAX_BANDS})",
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
      // Dedicated PEQ analytical response curve (strictly separate from 10-band Winamp EqualizerPanel)
      RecessedWell(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            HardwareText(
              text =
                if (parametricEqState.enabled) {
                  "24-BAND ANALYTICAL CURVE (20 HZ – 20 KHZ)"
                } else {
                  "PEQ BYPASSED (CURVE PREVIEW)"
                },
              color = if (parametricEqState.enabled) skin.vfd.phosphorPrimary else skin.vfd.phosphorDim,
            )
            Text(
              text = String.format(Locale.US, "%+.1f dB PRE", parametricEqState.preampDb),
              style = skin.typography.microLabel,
              color = skin.vfd.phosphorPrimary,
            )
          }
          PeqResponseCurveCanvas(
            state = parametricEqState,
            modifier = Modifier.fillMaxWidth().height(72.dp),
          )
        }
      }

      SettingsSectionHeader(title = "PEQ ENGINE & IMPORT")
      SettingsCardWell {
        SettingsToggleRow(
          title = "Enable Parametric EQ",
          subtitle = "Independent 64-bit Double DF2T stage stacked ahead of classic 10-Band EQ.",
          checked = parametricEqState.enabled,
          onCheckedChange = onSetPeqEnabled,
        )

        val clampedPreamp =
          parametricEqState.preampDb.coerceIn(PeqProfile.MIN_PREAMP_DB, PeqProfile.MAX_PREAMP_DB)
        val normPreamp =
          ((clampedPreamp - PeqProfile.MIN_PREAMP_DB) / (PeqProfile.MAX_PREAMP_DB - PeqProfile.MIN_PREAMP_DB)).coerceIn(0f, 1f)
        SettingsSliderRow(
          title = "PEQ Preamp",
          valueLabel = String.format(Locale.US, "%+.1f dB", clampedPreamp),
          value0To1 = normPreamp,
          trackStyle = SliderTrackStyle.CENTER_BALANCE,
          stepCount = 72,
          hapticOnDetent = true,
          onDoubleTap = { onSetPeqPreampDb(0f) },
          onValueChange = { frac ->
            val db = PeqProfile.MIN_PREAMP_DB + frac * (PeqProfile.MAX_PREAMP_DB - PeqProfile.MIN_PREAMP_DB)
            val snapped = ((db * 2f).roundToInt() / 2f).coerceIn(PeqProfile.MIN_PREAMP_DB, PeqProfile.MAX_PREAMP_DB)
            onSetPeqPreampDb(snapped)
          },
        )

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          BeveledButton(
            label = "AUTO HEADROOM",
            onClick = onApplyAutoHeadroom,
            modifier = Modifier.weight(1f).height(28.dp),
          )
          BeveledButton(
            label = "IMPORT .TXT",
            onClick = onImportAutoEqTxt,
            modifier = Modifier.weight(1f).height(28.dp),
          )
          BeveledButton(
            label = "+ BAND",
            enabled = parametricEqState.bands.size < PeqProfile.MAX_BANDS,
            onClick = {
              if (parametricEqState.bands.size < PeqProfile.MAX_BANDS) {
                onUpdateBands(parametricEqState.bands + PeqBand())
              }
            },
            modifier = Modifier.height(28.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
          )
        }
      }

      if (peqProfiles.isNotEmpty()) {
        SettingsSectionHeader(title = "SAVED AUTOEQ / PEQ PROFILES")
        SettingsCardWell {
          peqProfiles.forEachIndexed { idx, profile ->
            if (idx > 0) SettingsDivider()
            val isSelected = profile.id == parametricEqState.activeProfileId
            Row(
              modifier =
                Modifier
                  .fillMaxWidth()
                  .clickable { onApplyProfile(profile) }
                  .padding(vertical = 2.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = profile.name.uppercase(),
                  style = skin.typography.buttonLabel,
                  color = if (isSelected) skin.vfd.phosphorBright else skin.chassis.labelText,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  text = "${profile.bands.size} bands · Pre ${String.format(Locale.US, "%+.1f", profile.preampDb)} dB",
                  style = skin.typography.microLabel,
                  color = skin.vfd.phosphorDim,
                )
              }
              BeveledButton(
                label = if (isSelected) "ACTIVE" else "LOAD",
                onClick = { onApplyProfile(profile) },
                modifier = Modifier.height(26.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              )
              BeveledButton(
                label = "DEL",
                onClick = { pendingDeleteProfile = profile },
                modifier = Modifier.height(26.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              )
            }
          }
        }
      }

      if (AudiophileFeatureFlags.ENABLE_PER_DEVICE_PROFILES) {
        SettingsSectionHeader(title = "PER-DEVICE AUTO-PROFILES")
        SettingsCardWell {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = activeOutputDevice.displayName.uppercase(),
                style = skin.typography.buttonLabel,
                color = skin.vfd.phosphorPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text = "Type: ${activeOutputDevice.type.name} · Binds active PEQ & BS2B preset automatically.",
                style = skin.typography.microLabel,
                color = skin.chassis.labelMuted,
                maxLines = 2,
              )
            }
            BeveledButton(
              label = "BIND DEVICE",
              onClick = onBindCurrentDevice,
              modifier = Modifier.height(28.dp),
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            )
          }

          deviceBindings.forEach { binding ->
            SettingsDivider()
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = binding.deviceDisplayName.uppercase(),
                  style = skin.typography.buttonLabel,
                  color = skin.chassis.labelText,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                val boundPeqName =
                  binding.peqProfileId?.let { id -> peqProfiles.firstOrNull { it.id == id }?.name ?: id }
                    ?: "None"
                val boundBs2b = binding.bs2bPresetName ?: "Unchanged"
                Text(
                  text = "PEQ: $boundPeqName · BS2B: $boundBs2b",
                  style = skin.typography.microLabel,
                  color = skin.vfd.phosphorDim,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
              BeveledButton(
                label = "UNBIND",
                onClick = { pendingUnbindDevice = binding },
                modifier = Modifier.height(26.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              )
            }
          }
        }
      }

      SettingsSectionHeader(title = "PARAMETRIC BANDS (${parametricEqState.bands.size})")
      if (parametricEqState.bands.isEmpty()) {
        SettingsCardWell {
          Text(
            text = "No parametric bands configured. Tap + BAND or IMPORT .TXT to load an AutoEQ profile.",
            style = skin.typography.microLabel,
            color = skin.chassis.labelMuted,
          )
        }
      } else {
        parametricEqState.bands.forEachIndexed { idx, band ->
          SettingsCardWell {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              HardwareText(text = "#${idx + 1}", color = skin.vfd.phosphorPrimary)
              BeveledLedToggleButton(
                label = if (band.enabled) "ON" else "OFF",
                checked = band.enabled,
                onClick = {
                  onUpdateBands(
                    parametricEqState.bands.toMutableList().apply {
                      this[idx] = band.copy(enabled = !band.enabled)
                    },
                  )
                },
                compact = true,
                modifier = Modifier.width(52.dp).height(24.dp),
              )
              BeveledButton(
                label = filterShortLabel(band.type),
                onClick = {
                  val values = BiquadFilterType.entries
                  val nextType = values[(values.indexOf(band.type) + 1) % values.size]
                  onUpdateBands(
                    parametricEqState.bands.toMutableList().apply {
                      this[idx] = band.copy(type = nextType)
                    },
                  )
                },
                modifier = Modifier.weight(1f).height(24.dp),
              )
              BeveledButton(
                label = "DEL",
                onClick = {
                  onUpdateBands(
                    parametricEqState.bands.toMutableList().apply { removeAt(idx) },
                  )
                },
                modifier = Modifier.height(24.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              )
            }

            // Logarithmic frequency slider 20 Hz .. 20,000 Hz
            val freqNorm = freqToLogNorm(band.frequencyHz)
            SettingsSliderRow(
              title = "Frequency",
              valueLabel =
                if (band.frequencyHz >= 1000.0) {
                  String.format(Locale.US, "%.2f kHz", band.frequencyHz / 1000.0)
                } else {
                  "${band.frequencyHz.roundToInt()} Hz"
                },
              value0To1 = freqNorm,
              trackStyle = SliderTrackStyle.INTENSITY_RAMP,
              onDoubleTap = {
                onUpdateBands(
                  parametricEqState.bands.toMutableList().apply {
                    this[idx] = band.copy(frequencyHz = 1000.0)
                  },
                )
              },
              onValueChange = { frac ->
                val hz = logNormToFreq(frac).coerceIn(20.0, 20_000.0)
                onUpdateBands(
                  parametricEqState.bands.toMutableList().apply {
                    this[idx] = band.copy(frequencyHz = hz)
                  },
                )
              },
            )

            if (filterUsesGain(band.type)) {
              val gainNorm = ((band.gainDb + PeqBand.MAX_GAIN_DB) / (2f * PeqBand.MAX_GAIN_DB)).coerceIn(0f, 1f)
              SettingsSliderRow(
                title = "Gain",
                valueLabel = String.format(Locale.US, "%+.1f dB", band.gainDb),
                value0To1 = gainNorm,
                trackStyle = SliderTrackStyle.CENTER_BALANCE,
                stepCount = 96,
                hapticOnDetent = true,
                onDoubleTap = {
                  onUpdateBands(
                    parametricEqState.bands.toMutableList().apply {
                      this[idx] = band.copy(gainDb = 0f)
                    },
                  )
                },
                onValueChange = { frac ->
                  val raw = -PeqBand.MAX_GAIN_DB + frac * (2f * PeqBand.MAX_GAIN_DB)
                  val snapped = ((raw * 2f).roundToInt() / 2f).coerceIn(-PeqBand.MAX_GAIN_DB, PeqBand.MAX_GAIN_DB)
                  onUpdateBands(
                    parametricEqState.bands.toMutableList().apply {
                      this[idx] = band.copy(gainDb = snapped)
                    },
                  )
                },
              )
            }

            val qNorm = ((band.q.coerceIn(0.1, 18.0) - 0.1) / 17.9).toFloat().coerceIn(0f, 1f)
            SettingsSliderRow(
              title = "Q Factor",
              valueLabel = String.format(Locale.US, "%.2f", band.q),
              value0To1 = qNorm,
              trackStyle = SliderTrackStyle.INTENSITY_RAMP,
              onDoubleTap = {
                onUpdateBands(
                  parametricEqState.bands.toMutableList().apply {
                    this[idx] = band.copy(q = BiquadFilter.DEFAULT_Q)
                  },
                )
              },
              onValueChange = { frac ->
                val newQ = (0.1 + frac * 17.9).coerceIn(0.1, 18.0)
                val snapped = ((newQ * 20.0).roundToInt() / 20.0).coerceIn(0.1, 18.0)
                onUpdateBands(
                  parametricEqState.bands.toMutableList().apply {
                    this[idx] = band.copy(q = snapped)
                  },
                )
              },
            )
          }
        }
      }
    }
  }

  pendingDeleteProfile?.let { profile ->
    SettingsConfirmDialog(
      title = "DELETE PEQ PROFILE?",
      headline = profile.name.uppercase(),
      detail = "Delete saved Parametric EQ profile \"${profile.name}\" and unbind it from any output devices?",
      confirmLabel = "DELETE",
      onConfirm = {
        pendingDeleteProfile = null
        onDeleteProfile(profile.id)
      },
      onDismiss = { pendingDeleteProfile = null },
    )
  }

  pendingUnbindDevice?.let { binding ->
    SettingsConfirmDialog(
      title = "UNBIND OUTPUT DEVICE?",
      headline = binding.deviceDisplayName.uppercase(),
      detail = "Remove automatic PEQ/BS2B binding for \"${binding.deviceDisplayName}\"?",
      confirmLabel = "UNBIND",
      onConfirm = {
        pendingUnbindDevice = null
        onDeleteDeviceBinding(binding.deviceKey)
      },
      onDismiss = { pendingUnbindDevice = null },
    )
  }
}

@Composable
private fun PeqResponseCurveCanvas(
  state: ParametricEqState,
  modifier: Modifier = Modifier,
) {
  val skin = LocalDroidAmpSkin.current
  val responseBins =
    remember(state) {
      val sr = 48_000
      val coeffs =
        state.bands.filter { it.enabled }.map { band ->
          BiquadFilter.design(
            type = band.type,
            sampleRateHz = sr,
            centerFreqHz = band.frequencyHz,
            gainDb = band.gainDb,
            q = band.q,
            maxGainDb = PeqBand.MAX_GAIN_DB,
          )
        }
      val binCount = 72
      val lnMin = ln(20.0)
      val lnMax = ln(20_000.0)
      val preamp = state.preampDb.toDouble()
      FloatArray(binCount) { i ->
        val freq = exp(lnMin + (lnMax - lnMin) * (i.toDouble() / (binCount - 1)))
        var sumDb = preamp
        for (c in coeffs) {
          sumDb += BiquadFilter.magnitudeDbAt(c, freq, sr)
        }
        sumDb.toFloat().coerceIn(-24f, 24f)
      }
    }

  val curvePath = remember { Path() }
  val curveStroke = remember { Stroke(width = 2.2f) }
  Canvas(modifier = modifier) {
    val midY = size.height * 0.5f
    drawLine(
      color = skin.vfd.eqCurveZeroLine,
      start = Offset(0f, midY),
      end = Offset(size.width, midY),
      strokeWidth = 1f,
    )
    if (responseBins.isEmpty()) return@Canvas
    val stepX = size.width / (responseBins.size - 1).coerceAtLeast(1)
    curvePath.rewind()
    val strokeColor = if (state.enabled) skin.vfd.eqCurveStroke else skin.vfd.phosphorDim
    for (idx in responseBins.indices) {
      val norm = ((responseBins[idx] + 24f) / 48f).coerceIn(0f, 1f)
      val x = idx * stepX
      val y = size.height - norm * size.height
      if (idx == 0) curvePath.moveTo(x, y) else curvePath.lineTo(x, y)
    }
    drawPath(path = curvePath, color = strokeColor, style = curveStroke)
  }
}

private fun filterShortLabel(type: BiquadFilterType): String =
  when (type) {
    BiquadFilterType.PEAKING -> "PEAKING (PK)"
    BiquadFilterType.LOW_SHELF -> "LOW SHELF (LS)"
    BiquadFilterType.HIGH_SHELF -> "HIGH SHELF (HS)"
    BiquadFilterType.LOW_PASS -> "LOW PASS (LP)"
    BiquadFilterType.HIGH_PASS -> "HIGH PASS (HP)"
    BiquadFilterType.NOTCH -> "NOTCH"
    BiquadFilterType.ALL_PASS -> "ALL PASS"
  }

private fun filterUsesGain(type: BiquadFilterType): Boolean =
  type == BiquadFilterType.PEAKING ||
    type == BiquadFilterType.LOW_SHELF ||
    type == BiquadFilterType.HIGH_SHELF

private fun freqToLogNorm(freqHz: Double): Float {
  val clamped = freqHz.coerceIn(20.0, 20_000.0)
  return (ln(clamped / 20.0) / ln(1000.0)).toFloat().coerceIn(0f, 1f)
}

private fun logNormToFreq(norm: Float): Double =
  20.0 * 1000.0.pow(norm.coerceIn(0f, 1f).toDouble())
