package com.droidamp.player.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Instrumentation-only recomposition observer used by `EmulatorPerformanceGateTest`.
 * Null in production builds (a single static null read with zero allocations or subscriptions).
 */
internal val LocalRecompositionObserver = staticCompositionLocalOf<((String) -> Unit)?> { null }

@Suppress("NOTHING_TO_INLINE")
@Composable
@NonRestartableComposable
internal inline fun ObserveRecomposition(tag: String) {
  val observer = LocalRecompositionObserver.current
  if (observer != null) {
    SideEffect { observer(tag) }
  }
}
