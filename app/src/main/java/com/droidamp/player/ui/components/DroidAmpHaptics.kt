package com.droidamp.player.ui.components

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalView

/**
 * Hardware-grade tactile actuator feedback controller for DroidAmp controls:
 * - [performSwitchClick]: crisp mechanical switch click for buttons, toggles, nav rows, and headers.
 * - [performPotTick]: rate-limited fine analog pot micro-ticks while sweeping continuous sliders/EQ.
 * - [performDetentSnap]: firmer snap tick for `0 dB` / center detents, stepped notches, resets, and end-stops.
 */
@Stable
class DroidAmpHapticController(
  private val view: View,
  private val isEnabledProvider: () -> Boolean,
) {
  private var lastPotTickMs: Long = 0L

  fun performSwitchClick() {
    if (!isEnabledProvider()) return
    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
  }

  fun performPotTick() {
    if (!isEnabledProvider()) return
    val now = SystemClock.uptimeMillis()
    if (now - lastPotTickMs < MIN_POT_TICK_INTERVAL_MS) return
    lastPotTickMs = now
    val constant =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
      } else {
        HapticFeedbackConstants.CLOCK_TICK
      }
    view.performHapticFeedback(constant)
  }

  fun performDetentSnap() {
    if (!isEnabledProvider()) return
    lastPotTickMs = SystemClock.uptimeMillis()
    val constant =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        HapticFeedbackConstants.SEGMENT_TICK
      } else {
        HapticFeedbackConstants.CONTEXT_CLICK
      }
    view.performHapticFeedback(constant)
  }

  companion object {
    private const val MIN_POT_TICK_INTERVAL_MS = 18L
  }
}

@Composable
fun rememberDroidAmpHaptics(
  enabled: Boolean = LocalMotionLab.current.hapticFeedbackEnabled,
): DroidAmpHapticController {
  val view = LocalView.current
  val latestEnabledState = rememberUpdatedState(enabled)
  return remember(view) {
    DroidAmpHapticController(
      view = view,
      isEnabledProvider = { latestEnabledState.value },
    )
  }
}
