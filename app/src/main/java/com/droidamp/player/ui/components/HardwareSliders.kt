package com.droidamp.player.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.droidamp.player.skin.LocalDroidAmpSkin
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

enum class SliderTrackStyle {
  SEEKBAR,
  INTENSITY_RAMP,
  CENTER_BALANCE,
}

private data class SliderSyncSnapshot(
  val value: Float,
  val isBusy: Boolean,
  val reducedMotion: Boolean,
)

internal fun computeMagneticDragNorm(
  rawNorm: Float,
  stepCount: Int,
  reducedMotion: Boolean,
): Float {
  val clamped = rawNorm.coerceIn(0f, 1f)
  if (stepCount <= 0 || reducedMotion) return clamped
  val snappedNorm = ((clamped * stepCount).roundToInt() / stepCount.toFloat()).coerceIn(0f, 1f)
  val maxYield = 0.35f / stepCount.toFloat()
  val yieldOffset = ((clamped - snappedNorm) * 0.28f).coerceIn(-maxYield, maxYield)
  return (snappedNorm + yieldOffset).coerceIn(0f, 1f)
}

/**
 * Hardware horizontal fader for Position Seekbar, independent Winamp Volume (`0..255`),
 * Stereo Balance (`-127..+127`), and Settings stepped/detented parameters, with synchronous
 * drag tracking, magnetic notch yield, pot/detent haptics, and critically-damped glide on jumps.
 */
@Composable
fun HorizontalHardwareSlider(
  value: Float, // normalized 0f..1f
  onValueChange: (Float) -> Unit,
  modifier: Modifier = Modifier,
  onDragFinished: () -> Unit = {},
  onDragCancelled: (() -> Unit)? = null,
  onDoubleTap: (() -> Unit)? = null,
  trackStyle: SliderTrackStyle = SliderTrackStyle.SEEKBAR,
  height: Dp = 24.dp,
  thumbWidth: Dp = 18.dp,
  stepCount: Int = 0,
  hapticOnDetent: Boolean = false,
  centerDetentHaptic: Boolean = false,
  contentDescription: String? = null,
  stateDescriptionText: String? = null,
) {
  val skin = LocalDroidAmpSkin.current
  val motionLab = LocalMotionLab.current
  val droidHaptics = rememberDroidAmpHaptics()
  val scope = rememberCoroutineScope()
  val latestValue by rememberUpdatedState(value)
  val latestOnChange by rememberUpdatedState(onValueChange)
  val latestOnFinished by rememberUpdatedState(onDragFinished)
  val latestOnCancelled by rememberUpdatedState(onDragCancelled)
  val latestOnDoubleTap by rememberUpdatedState(onDoubleTap)
  val latestMotionLab by rememberUpdatedState(motionLab)
  val latestStepCount by rememberUpdatedState(stepCount)
  val latestHapticOnDetent by rememberUpdatedState(hapticOnDetent)
  val latestCenterDetentHaptic by rememberUpdatedState(centerDetentHaptic)

  var dragVisualNorm by remember { mutableFloatStateOf(value.coerceIn(0f, 1f)) }
  val settleAnim = remember { Animatable(value.coerceIn(0f, 1f)) }
  var isFingerDragging by remember { mutableStateOf(false) }
  var isSettlingRelease by remember { mutableStateOf(false) }

  LaunchedEffect(Unit) {
    snapshotFlow {
      SliderSyncSnapshot(
        value = latestValue,
        isBusy = isFingerDragging || isSettlingRelease,
        reducedMotion = latestMotionLab.reducedMotion,
      )
    }.collectLatest { snap ->
      if (snap.isBusy) return@collectLatest
      val clamped = snap.value.coerceIn(0f, 1f)
      if (!snap.reducedMotion && abs(clamped - settleAnim.value) >= 0.025f) {
        settleAnim.animateTo(clamped, DroidAmpMotion.DetentSnapSpring)
      } else {
        settleAnim.snapTo(clamped)
      }
    }
  }

  Canvas(
    modifier =
      modifier
        .fillMaxWidth()
        .height(height)
        .semantics {
          if (!contentDescription.isNullOrBlank()) {
            this.contentDescription = contentDescription
          }
          if (!stateDescriptionText.isNullOrBlank()) {
            this.stateDescription = stateDescriptionText
          }
          val safeSteps = if (latestStepCount > 1) latestStepCount - 1 else 0
          progressBarRangeInfo =
            ProgressBarRangeInfo(
              current = latestValue.coerceIn(0f, 1f),
              range = 0f..1f,
              steps = safeSteps,
            )
          setProgress { targetValue ->
            val clamped = targetValue.coerceIn(0f, 1f)
            val resolved =
              if (latestStepCount > 0) {
                ((clamped * latestStepCount).roundToInt() / latestStepCount.toFloat()).coerceIn(0f, 1f)
              } else {
                clamped
              }
            latestOnChange(resolved)
            latestOnFinished()
            true
          }
        }
        .pointerInput(Unit) {
          var lastTapTimeMs = 0L
          var lastTapX = Float.NaN
          var settleJob: Job? = null
          awaitEachGesture {
            val preTouchValue = latestValue
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.isConsumed) return@awaitEachGesture
            settleJob?.cancel()
            isSettlingRelease = false

            val downTimeMs = System.currentTimeMillis()
            val downPos = down.position
            val slopPx = viewConfiguration.touchSlop
            val doubleTapSlopPx = slopPx * 2f
            var isDragging = false
            var lastSentNorm = Float.NaN

            val initClamped = preTouchValue.coerceIn(0f, 1f)
            var lastDetentStep =
              if (latestStepCount > 0) (initClamped * latestStepCount).roundToInt() else -1
            var lastTickBucket = (initClamped * 40f).roundToInt()
            var wasAtCenterDetent =
              (latestCenterDetentHaptic || trackStyle == SliderTrackStyle.CENTER_BALANCE) &&
                abs(initClamped - 0.5f) < 0.018f
            var wasAtEndStop = initClamped <= 0.005f || initClamped >= 0.995f

            val emitDragHaptics: (Float, Boolean) -> Unit = { rawNorm, forceInitialTick ->
              val steps = latestStepCount
              if (steps > 0) {
                val step = (rawNorm * steps).roundToInt().coerceIn(0, steps)
                if (step != lastDetentStep) {
                  val isDetent =
                    step == 0 ||
                      step == steps ||
                      ((latestCenterDetentHaptic || trackStyle == SliderTrackStyle.CENTER_BALANCE) && step * 2 == steps) ||
                      latestHapticOnDetent ||
                      steps <= 16
                  if (isDetent) {
                    droidHaptics.performDetentSnap()
                  } else {
                    droidHaptics.performPotTick()
                  }
                  lastDetentStep = step
                } else if (forceInitialTick) {
                  droidHaptics.performPotTick()
                }
              } else {
                val atCenter =
                  (latestCenterDetentHaptic || trackStyle == SliderTrackStyle.CENTER_BALANCE) &&
                    abs(rawNorm - 0.5f) < 0.018f
                val atEnd = rawNorm <= 0.005f || rawNorm >= 0.995f
                val bucket = (rawNorm * 40f).roundToInt()
                when {
                  (atCenter && !wasAtCenterDetent) || (atEnd && !wasAtEndStop) -> {
                    droidHaptics.performDetentSnap()
                  }
                  bucket != lastTickBucket -> {
                    droidHaptics.performPotTick()
                  }
                  forceInitialTick -> {
                    droidHaptics.performPotTick()
                  }
                }
                wasAtCenterDetent = atCenter
                wasAtEndStop = atEnd
                lastTickBucket = bucket
              }
            }

            while (true) {
              val event = awaitPointerEvent()
              if (event.changes.count { it.pressed } >= 2) {
                if (isDragging && System.currentTimeMillis() - downTimeMs <= 180L && trackStyle != SliderTrackStyle.SEEKBAR) {
                  latestOnChange(preTouchValue)
                }
                isDragging = false
                isFingerDragging = false
                lastTapTimeMs = 0L
                lastTapX = Float.NaN
                latestOnCancelled?.invoke()
                break
              }
              val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
              if (change.isConsumed) {
                if (isDragging && System.currentTimeMillis() - downTimeMs <= 180L && trackStyle != SliderTrackStyle.SEEKBAR) {
                  latestOnChange(preTouchValue)
                }
                isDragging = false
                isFingerDragging = false
                lastTapTimeMs = 0L
                lastTapX = Float.NaN
                latestOnCancelled?.invoke()
                break
              }
              if (!change.pressed) {
                if (isDragging) {
                  val norm = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                  if (lastSentNorm.isNaN() || abs(norm - lastSentNorm) > 0.0005f) {
                    emitDragHaptics(norm, false)
                    latestOnChange(norm)
                  }
                  val releaseFrom = dragVisualNorm
                  latestOnFinished()
                  val steps = latestStepCount
                  val releaseTarget =
                    if (steps > 0) {
                      ((norm * steps).roundToInt() / steps.toFloat()).coerceIn(0f, 1f)
                    } else if (trackStyle == SliderTrackStyle.SEEKBAR) {
                      norm
                    } else {
                      latestValue.coerceIn(0f, 1f)
                    }
                  settleJob?.cancel()
                  isSettlingRelease = true
                  settleJob =
                    scope.launch {
                      try {
                        settleAnim.snapTo(releaseFrom)
                        isFingerDragging = false
                        if (latestMotionLab.reducedMotion) {
                          settleAnim.snapTo(releaseTarget)
                        } else if (steps > 0) {
                          settleAnim.animateTo(releaseTarget, DroidAmpMotion.DetentSnapSpring)
                        } else {
                          settleAnim.snapTo(releaseTarget)
                        }
                      } finally {
                        isSettlingRelease = false
                      }
                    }
                } else {
                  val now = System.currentTimeMillis()
                  if (
                    latestOnDoubleTap != null &&
                    now - lastTapTimeMs <= viewConfiguration.doubleTapTimeoutMillis &&
                    !lastTapX.isNaN() &&
                    abs(change.position.x - lastTapX) <= doubleTapSlopPx
                  ) {
                    lastTapTimeMs = 0L
                    lastTapX = Float.NaN
                    droidHaptics.performDetentSnap()
                    latestOnDoubleTap?.invoke()
                  } else {
                    lastTapTimeMs = now
                    lastTapX = change.position.x
                    val norm = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    if (latestStepCount > 0 || latestHapticOnDetent || latestCenterDetentHaptic) {
                      droidHaptics.performDetentSnap()
                    } else {
                      droidHaptics.performPotTick()
                    }
                    latestOnChange(norm)
                    latestOnFinished()
                  }
                }
                break
              }
              val dx = change.position.x - downPos.x
              val dy = change.position.y - downPos.y
              if (!isDragging && abs(dy) > slopPx && abs(dy) > abs(dx) * 1.35f) {
                // Allow enclosing vertical scrollers (e.g., Settings) to claim intentional vertical drags.
                lastTapTimeMs = 0L
                lastTapX = Float.NaN
                break
              }
              var startedJustNow = false
              if (!isDragging && abs(dx) >= slopPx * 0.25f && abs(dx) >= abs(dy) * 0.75f) {
                isDragging = true
                startedJustNow = true
                lastTapTimeMs = 0L
                lastTapX = Float.NaN
                dragVisualNorm =
                  computeMagneticDragNorm(
                    rawNorm = initClamped,
                    stepCount = latestStepCount,
                    reducedMotion = latestMotionLab.reducedMotion,
                  )
                isFingerDragging = true
              }
              if (isDragging) {
                change.consume()
                val norm = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                dragVisualNorm =
                  computeMagneticDragNorm(
                    rawNorm = norm,
                    stepCount = latestStepCount,
                    reducedMotion = latestMotionLab.reducedMotion,
                  )
                emitDragHaptics(norm, startedJustNow)
                lastSentNorm = norm
                latestOnChange(norm)
              }
            }
          }
        },
  ) {
    val thumbW = thumbWidth.toPx()
    val trackHeight = (size.height * 0.48f).coerceAtLeast(10f)
    val trackTop = (size.height - trackHeight) * 0.5f
    val norm = (if (isFingerDragging) dragVisualNorm else settleAnim.value).coerceIn(0f, 1f)

    // Check if active `.wsz` skin supplies sprite track frames / thumb for this slider
    val spriteTrack =
      when (trackStyle) {
        SliderTrackStyle.SEEKBAR -> skin.sprites.seekbarTrack
        SliderTrackStyle.INTENSITY_RAMP -> {
          val frames = skin.sprites.volumeTrackFrames
          if (frames.isNotEmpty()) {
            frames[(norm * (frames.size - 1)).roundToInt().coerceIn(0, frames.lastIndex)]
          } else {
            null
          }
        }
        SliderTrackStyle.CENTER_BALANCE -> {
          val frames = skin.sprites.balanceTrackFrames
          if (frames.isNotEmpty()) {
            val delta = abs(norm - 0.5f) * 2f
            frames[(delta * (frames.size - 1)).roundToInt().coerceIn(0, frames.lastIndex)]
          } else {
            null
          }
        }
      }

    val spriteThumb =
      when (trackStyle) {
        SliderTrackStyle.SEEKBAR -> skin.sprites.seekbarThumb
        SliderTrackStyle.INTENSITY_RAMP -> skin.sprites.volumeThumb
        SliderTrackStyle.CENTER_BALANCE -> skin.sprites.balanceThumb
      }

    if (spriteTrack != null) {
      drawImage(
        image = spriteTrack,
        dstOffset = IntOffset(0, trackTop.roundToInt()),
        dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), trackHeight.roundToInt().coerceAtLeast(1)),
        filterQuality = FilterQuality.None,
      )
    } else {
      // Recessed track well
      drawRect(
        color = skin.vfd.wellBackground,
        topLeft = Offset(0f, trackTop),
        size = Size(size.width, trackHeight),
      )

      when (trackStyle) {
        SliderTrackStyle.SEEKBAR -> {
          drawRect(
            color = skin.vfd.phosphorDim,
            topLeft = Offset(2f, trackTop + 2f),
            size = Size(((size.width - 4f) * norm).coerceAtLeast(0f), (trackHeight - 4f).coerceAtLeast(2f)),
          )
        }
        SliderTrackStyle.INTENSITY_RAMP -> {
          val color = skin.visualizer.spectrumColorForLevel(norm)
          drawRect(
            color = color.copy(alpha = 0.85f),
            topLeft = Offset(2f, trackTop + 2f),
            size = Size(((size.width - 4f) * norm).coerceAtLeast(0f), (trackHeight - 4f).coerceAtLeast(2f)),
          )
        }
        SliderTrackStyle.CENTER_BALANCE -> {
          val center = size.width * 0.5f
          val delta = abs(norm - 0.5f) * 2f
          val fillColor = skin.visualizer.spectrumColorForLevel(delta)
          val xPos = norm * size.width
          val left = minOf(center, xPos)
          val fillW = abs(xPos - center)
          drawRect(
            color = fillColor.copy(alpha = 0.85f),
            topLeft = Offset(left, trackTop + 2f),
            size = Size(fillW, (trackHeight - 4f).coerceAtLeast(2f)),
          )
          // Center detent tick
          drawLine(
            color = skin.chassis.labelMuted,
            start = Offset(center, trackTop - 3f),
            end = Offset(center, trackTop + trackHeight + 3f),
            strokeWidth = 1.5f,
          )
        }
      }

      // Recessed track border
      drawLine(skin.bevel.wellBorderDark, Offset(0f, trackTop), Offset(size.width, trackTop), 1.5f)
      drawLine(skin.bevel.wellBorderDark, Offset(0f, trackTop), Offset(0f, trackTop + trackHeight), 1.5f)
      drawLine(
        skin.bevel.wellBorderLight,
        Offset(0f, trackTop + trackHeight),
        Offset(size.width, trackTop + trackHeight),
        1.5f,
      )
      drawLine(
        skin.bevel.wellBorderLight,
        Offset(size.width, trackTop),
        Offset(size.width, trackTop + trackHeight),
        1.5f,
      )
      if (stepCount in 2..16) {
        val usableW = (size.width - thumbW).coerceAtLeast(1f)
        val halfThumb = thumbW * 0.5f
        val tickStroke = 1.dp.toPx()
        for (i in 0..stepCount) {
          val tx = halfThumb + (i / stepCount.toFloat()) * usableW
          drawLine(
            color = skin.chassis.labelMuted.copy(alpha = 0.65f),
            start = Offset(tx, trackTop - 2.dp.toPx()),
            end = Offset(tx, trackTop + trackHeight + 2.dp.toPx()),
            strokeWidth = tickStroke,
          )
        }
      }
    }

    // Thumb cap (sprite if provided by .wsz, else beveled metallic thumb)
    val thumbX = ((size.width - thumbW) * norm).coerceIn(0f, (size.width - thumbW).coerceAtLeast(0f))
    val thumbH = (size.height * 0.82f).coerceAtLeast(14f)
    val thumbTop = (size.height - thumbH) * 0.5f

    if (spriteThumb != null) {
      drawImage(
        image = spriteThumb,
        dstOffset = IntOffset(thumbX.roundToInt(), thumbTop.roundToInt()),
        dstSize = IntSize(thumbW.roundToInt().coerceAtLeast(1), thumbH.roundToInt().coerceAtLeast(1)),
        filterQuality = FilterQuality.None,
      )
    } else {
      drawRect(
        color = skin.bevel.sliderThumbFace,
        topLeft = Offset(thumbX, thumbTop),
        size = Size(thumbW, thumbH),
      )
      // Highlight top/left
      drawLine(skin.bevel.sliderThumbTop, Offset(thumbX, thumbTop), Offset(thumbX + thumbW, thumbTop), 2f)
      drawLine(skin.bevel.sliderThumbTop, Offset(thumbX, thumbTop), Offset(thumbX, thumbTop + thumbH), 2f)
      // Shadow bottom/right
      drawLine(
        skin.bevel.shadowOuter,
        Offset(thumbX, thumbTop + thumbH),
        Offset(thumbX + thumbW, thumbTop + thumbH),
        2f,
      )
      drawLine(
        skin.bevel.shadowOuter,
        Offset(thumbX + thumbW, thumbTop),
        Offset(thumbX + thumbW, thumbTop + thumbH),
        2f,
      )
      // Tactile vertical grip notch in center of thumb
      val notchX = thumbX + thumbW * 0.5f
      drawLine(
        skin.bevel.sliderThumbGroove,
        Offset(notchX, thumbTop + 3f),
        Offset(notchX, thumbTop + thumbH - 3f),
        1.5f,
      )
    }
  }
}
