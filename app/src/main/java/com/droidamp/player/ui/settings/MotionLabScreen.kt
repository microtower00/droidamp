package com.droidamp.player.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.storage.MotionLabConfig
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.BeveledLedToggleButton
import com.droidamp.player.ui.components.LocalMotionLab
import com.droidamp.player.ui.components.RecessedWell

/**
 * Single-viewport developer showcase & diagnostic toggle page for the 5 Motion Quick Wins (`M1`–`M5`).
 * Designed to fit all toggles cleanly in one un-scrolled phone screenshot for instant lock-in feedback.
 */
@Composable
fun MotionLabScreen(
  config: MotionLabConfig,
  onUpdateMotionLab: ((MotionLabConfig) -> MotionLabConfig) -> Unit,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val skin = LocalDroidAmpSkin.current
  val motionRuntime = LocalMotionLab.current

  SettingsSubScreenScaffold(
    title = "MOTION LAB [DEV]",
    onBack = onBack,
    modifier = modifier,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxSize()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 8.dp, vertical = 4.dp),
      verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
      RecessedWell(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 5.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = "QUICK WINS: ${config.enabledCount}/${MotionLabConfig.TOTAL_QUICK_WINS} ON",
            style = skin.typography.vfdInfo,
            color = skin.vfd.phosphorBright,
            maxLines = 1,
          )
          Text(
            text = if (motionRuntime.reducedMotion) "REDUCED MOTION ON" else "SCREENSHOT TO LOCK IN",
            style = skin.typography.microLabel,
            color = if (motionRuntime.reducedMotion) skin.vfd.ledAmber else skin.vfd.phosphorDim,
            maxLines = 1,
          )
        }
      }

      RecessedWell(
        modifier = Modifier.fillMaxWidth(),
        backgroundColor = skin.chassis.panelSurfaceAlt,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          MotionLabToggleRow(
            title = "[M1] QUEUE REFLOW & LIFT",
            cue = "animateItem glide, pickup rails, drop settle, ▲/▼",
            checked = config.queueReorderMotion,
            onCheckedChange = { enabled ->
              onUpdateMotionLab { it.copy(queueReorderMotion = enabled) }
            },
          )
          SettingsDivider()
          MotionLabToggleRow(
            title = "[M2] VELOCITY RACK PAN",
            cue = "Fling velocity carryover, EQ shutter, bar sync",
            checked = config.rackPanVelocitySync,
            onCheckedChange = { enabled ->
              onUpdateMotionLab { it.copy(rackPanVelocitySync = enabled) }
            },
          )
          SettingsDivider()
          MotionLabToggleRow(
            title = "[M3] SETTINGS EXIT DETENT",
            cue = "160dp amber tension bar, latch bump & recoil",
            checked = config.settingsExitDetentMotion,
            onCheckedChange = { enabled ->
              onUpdateMotionLab { it.copy(settingsExitDetentMotion = enabled) }
            },
          )
          SettingsDivider()
          MotionLabToggleRow(
            title = "[M4] SPATIAL NAV SLIDES",
            cue = "Library depth, Settings sub-routes, sliders",
            checked = config.spatialNavTransitions,
            onCheckedChange = { enabled ->
              onUpdateMotionLab { it.copy(spatialNavTransitions = enabled) }
            },
          )
          SettingsDivider()
          MotionLabToggleRow(
            title = "[M5] LEAF KEYS & LED GLOW",
            cue = "Draw-phase key sink, haptics & 260ms LED decay",
            checked = config.tactileSwitchesAndLeds,
            onCheckedChange = { enabled ->
              onUpdateMotionLab { it.copy(tactileSwitchesAndLeds = enabled) }
            },
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        BeveledButton(
          label = "ALL ON",
          highlighted = config.enabledCount == MotionLabConfig.TOTAL_QUICK_WINS,
          onClick = { onUpdateMotionLab { MotionLabConfig.all(true) } },
          modifier = Modifier.weight(1f).height(28.dp),
          contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
        )
        BeveledButton(
          label = "ALL OFF",
          highlighted = config.enabledCount == 0,
          onClick = { onUpdateMotionLab { MotionLabConfig.all(false) } },
          modifier = Modifier.weight(1f).height(28.dp),
          contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
        )
      }

      Text(
        text = "feat/motion-design-lab · M1–M5 live immediately · Deeper Craft in MOTION_ROADMAP.md",
        style = skin.typography.microLabel.copy(fontSize = 8.sp, lineHeight = 10.sp),
        color = skin.chassis.labelMuted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(horizontal = 2.dp),
      )
    }
  }
}

@Composable
private fun MotionLabToggleRow(
  title: String,
  cue: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
) {
  val skin = LocalDroidAmpSkin.current
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
      Text(
        text = title,
        style = skin.typography.buttonLabel,
        color = skin.chassis.labelText,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = cue,
        style = skin.typography.microLabel,
        color = skin.vfd.phosphorDim,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    BeveledLedToggleButton(
      label = if (checked) "ON" else "OFF",
      checked = checked,
      onClick = { onCheckedChange(!checked) },
      compact = true,
      enablePressHaptic = true,
      modifier = Modifier.width(56.dp).height(26.dp),
    )
  }
}
