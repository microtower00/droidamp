package com.droidamp.player.ui.components

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.droidamp.player.storage.MotionLabConfig

/**
 * Shared physics and phosphor timing tokens embodying DroidAmp's
 * "1999 Solid-State Hi-Fi Mechanism" motion language.
 */
object DroidAmpMotion {
  // Aluminum rails & stereo-tower pan (critically damped, zero rubbery bounce)
  val RackPanSpring = spring<Float>(dampingRatio = 0.94f, stiffness = 520f)
  val DetentSnapSpring = spring<Float>(dampingRatio = 0.88f, stiffness = 1100f)
  val EqBankMorphSpring = spring<Float>(dampingRatio = 0.95f, stiffness = 680f)
  val EqSolenoidResetSpring = spring<Float>(dampingRatio = 0.88f, stiffness = 1050f)

  // Micro-switches & queue rail reflow
  val SwitchReturnSpring = spring<Float>(dampingRatio = 0.92f, stiffness = 1600f)
  val QueueReflowSpring =
    spring<IntOffset>(
      dampingRatio = 0.92f,
      stiffness = 780f,
      visibilityThreshold = IntOffset.VisibilityThreshold,
    )
  val EqShutterSpring =
    spring<IntSize>(
      dampingRatio = 0.96f,
      stiffness = 620f,
      visibilityThreshold = IntSize.VisibilityThreshold,
    )
  val MicroBarShowSpring =
    spring<IntSize>(
      dampingRatio = 0.95f,
      stiffness = 820f,
      visibilityThreshold = IntSize.VisibilityThreshold,
    )
  val MicroBarHideSpring =
    spring<IntSize>(
      dampingRatio = 0.95f,
      stiffness = 900f,
      visibilityThreshold = IntSize.VisibilityThreshold,
    )
  val SettingsOverlaySpring =
    spring<IntOffset>(
      dampingRatio = 0.94f,
      stiffness = 700f,
      visibilityThreshold = IntOffset.VisibilityThreshold,
    )

  // VFD & LED asymmetric phosphor excitation
  val VfdPhosphorDecayEasing = CubicBezierEasing(0.22f, 1.0f, 0.36f, 1.0f)
  val MechanicalShutterEasing = CubicBezierEasing(0.20f, 0.0f, 0.0f, 1.0f)
  val LedIgniteSpec = tween<Color>(durationMillis = 35, easing = LinearOutSlowInEasing)
  val LedAfterglowSpec = tween<Color>(durationMillis = 260, easing = VfdPhosphorDecayEasing)
  val VfdBannerInSpec = tween<IntOffset>(durationMillis = 120, easing = VfdPhosphorDecayEasing)
  val VfdBannerOutSpec = tween<IntOffset>(durationMillis = 100, easing = LinearEasing)
  const val EqStaggerMsPerBand = 12L
}

data class MotionLabRuntime(
  val config: MotionLabConfig = MotionLabConfig(),
  val reducedMotion: Boolean = false,
  val hapticFeedbackEnabled: Boolean = true,
) {
  val queueReorderEnabled: Boolean get() = !reducedMotion && config.queueReorderMotion
  val rackPanVelocityEnabled: Boolean get() = !reducedMotion && config.rackPanVelocitySync
  val settingsExitDetentEnabled: Boolean get() = !reducedMotion && config.settingsExitDetentMotion
  val spatialNavEnabled: Boolean get() = !reducedMotion && config.spatialNavTransitions
  val tactileSwitchesEnabled: Boolean get() = !reducedMotion && config.tactileSwitchesAndLeds
  val tactilePressHapticsEnabled: Boolean get() = hapticFeedbackEnabled && config.tactileSwitchesAndLeds
}

val LocalMotionLab = compositionLocalOf { MotionLabRuntime() }

/**
 * Observes `Settings.Global.ANIMATOR_DURATION_SCALE` (`0f` = reduced-motion / animator off)
 * safely across headless JVM / Compose previews as well as live Android hardware.
 */
@Composable
fun rememberReducedMotionEnabled(): Boolean {
  val context = LocalContext.current
  val readReduced: () -> Boolean = {
    runCatching {
      Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
      ) == 0f
    }.getOrDefault(false)
  }

  var reduced by remember(context) { mutableStateOf(readReduced()) }

  DisposableEffect(context) {
    val resolver = runCatching { context.contentResolver }.getOrNull()
    val uri = runCatching { Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE) }.getOrNull()
    val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
    if (resolver == null || uri == null || mainLooper == null) {
      return@DisposableEffect onDispose {}
    }
    val observer =
      object : ContentObserver(Handler(mainLooper)) {
        override fun onChange(selfChange: Boolean) {
          reduced = readReduced()
        }
      }
    val registered =
      runCatching {
        resolver.registerContentObserver(uri, false, observer)
      }.isSuccess
    reduced = readReduced()
    onDispose {
      if (registered) {
        runCatching { resolver.unregisterContentObserver(observer) }
      }
    }
  }

  return reduced
}
