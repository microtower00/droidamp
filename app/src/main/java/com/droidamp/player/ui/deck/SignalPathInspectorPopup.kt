package com.droidamp.player.ui.deck

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.droidamp.player.audio.audiophile.SignalPathSnapshot
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.BeveledLedToggleButton
import com.droidamp.player.ui.components.ChassisTitleBar
import com.droidamp.player.ui.components.HardwarePanel
import com.droidamp.player.ui.components.HardwareText
import com.droidamp.player.ui.components.RecessedWell

/**
 * Retro Winamp VFD Signal Path Inspector popup opened by tapping the Deck's `[KBPS][KHZ]` readout.
 * Displays real-time 3-hop audio path telemetry and inline Loudness-Matched A/B True Bypass.
 */
@Composable
fun SignalPathInspectorPopup(
  snapshot: SignalPathSnapshot,
  abTrueBypassEnabled: Boolean,
  abBypassLoudnessMatched: Boolean,
  onToggleAbBypass: (Boolean) -> Unit,
  onToggleAbLoudnessMatch: (Boolean) -> Unit,
  onOpenAudiophileSettings: (() -> Unit)? = null,
  onDismiss: () -> Unit,
) {
  val skin = LocalDroidAmpSkin.current

  Dialog(onDismissRequest = onDismiss) {
    HardwarePanel(modifier = Modifier.fillMaxWidth()) {
      Column(modifier = Modifier.fillMaxWidth()) {
        ChassisTitleBar(
          title = "DROIDAMP // SIGNAL PATH INSPECTOR",
        )
        Column(
          modifier = Modifier.fillMaxWidth().padding(10.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          RecessedWell(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
          ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              SignalHopRow(
                hopIndex = "1. SOURCE",
                summary = snapshot.sourceSummary,
                highlightColor = skin.vfd.phosphorPrimary,
              )
              Box(
                modifier = Modifier.fillMaxWidth().height(1.dp).background(skin.chassis.divider),
              )
              SignalHopRow(
                hopIndex = "2. DSP ENGINE",
                summary = snapshot.dspBusSummary,
                detail =
                  if (snapshot.dspStages.isNotEmpty()) {
                    snapshot.dspStages.joinToString("  •  ")
                  } else {
                    "NO ACTIVE PROCESSING"
                  },
                highlightColor =
                  when {
                    snapshot.isBitPerfectActive -> skin.vfd.phosphorBright
                    snapshot.isAbBypassActive -> skin.vfd.ledAmber
                    else -> skin.vfd.phosphorPrimary
                  },
              )
              Box(
                modifier = Modifier.fillMaxWidth().height(1.dp).background(skin.chassis.divider),
              )
              SignalHopRow(
                hopIndex = "3. OUTPUT SINK",
                summary = snapshot.outputSummary,
                detail = if (snapshot.isVolumeFixed) "FIXED HARDWARE VOLUME" else null,
                highlightColor =
                  if (snapshot.isVolumeFixed) skin.vfd.ledAmber else skin.vfd.phosphorPrimary,
              )
            }
          }

          // Inline Loudness-Matched A/B True Bypass strip
          RecessedWell(
            modifier = Modifier.fillMaxWidth(),
            backgroundColor = skin.chassis.panelSurfaceAlt,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
          ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              HardwareText(
                text =
                  if (snapshot.isBitPerfectActive) {
                    "BIT-PERFECT ACTIVE (DSP BYPASSED BY USB MIXER)"
                  } else {
                    "INSTANT A/B COMPARISON"
                  },
              )
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                BeveledLedToggleButton(
                  label = if (abTrueBypassEnabled) "BYPASS ON" else "A/B BYPASS",
                  checked = abTrueBypassEnabled,
                  onClick = { onToggleAbBypass(!abTrueBypassEnabled) },
                  enabled = !snapshot.isBitPerfectActive,
                  enablePressHaptic = true,
                  modifier = Modifier.weight(1f).height(28.dp),
                )
                BeveledLedToggleButton(
                  label = "LEVEL MATCH",
                  checked = abBypassLoudnessMatched,
                  onClick = { onToggleAbLoudnessMatch(!abBypassLoudnessMatched) },
                  enabled = !snapshot.isBitPerfectActive,
                  enablePressHaptic = true,
                  modifier = Modifier.weight(1f).height(28.dp),
                )
              }
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            if (onOpenAudiophileSettings != null) {
              BeveledButton(
                label = "AUDIOPHILE DSP",
                onClick = {
                  onDismiss()
                  onOpenAudiophileSettings()
                },
                modifier = Modifier.weight(1f).height(28.dp),
              )
            } else {
              Spacer(Modifier.weight(1f))
            }
            BeveledButton(
              label = "CLOSE",
              onClick = onDismiss,
              modifier = Modifier.height(28.dp),
              contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun SignalHopRow(
  hopIndex: String,
  summary: String,
  highlightColor: androidx.compose.ui.graphics.Color,
  detail: String? = null,
) {
  val skin = LocalDroidAmpSkin.current
  Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(
      text = hopIndex,
      style = skin.typography.microLabel,
      color = skin.vfd.phosphorDim,
      maxLines = 1,
    )
    Text(
      text = summary,
      style = skin.typography.vfdInfo,
      color = highlightColor,
    )
    if (!detail.isNullOrBlank()) {
      Text(
        text = detail,
        style = skin.typography.microLabel,
        color = skin.vfd.phosphorDim,
      )
    }
  }
}
