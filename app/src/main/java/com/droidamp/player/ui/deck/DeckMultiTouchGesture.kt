package com.droidamp.player.ui.deck

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.droidamp.player.skin.TransportIconType
import kotlin.math.abs

/**
 * Draw-phase state holders & transient echoes driven by [deckTwoFingerGestures] so 2-finger
 * swipes and double-taps produce hardware feedback at 60-120fps without container recompositions.
 */
data class DeckGestureVisualState(
  val chassisNudgePxProvider: () -> Float = { 0f },
  val swipeChargeProvider: () -> Float = { 0f },
  val vfdFlashAlphaProvider: () -> Float = { 0f },
  val statusGlyphScaleProvider: () -> Float = { 1f },
  val forcedPressedButton: TransportIconType? = null,
  val marqueeOverride: String? = null,
)

data class DeckPointerSample(
  val id: Long,
  val x: Float,
  val y: Float,
)

sealed interface DeckGestureCommit {
  data object SwipeNext : DeckGestureCommit
  data object SwipePrev : DeckGestureCommit
  data object SwipeCancelled : DeckGestureCommit
  data object DoubleTapPlayPause : DeckGestureCommit
}

data class DeckGestureStep(
  val consumeAll: Boolean = false,
  val activeSwipeDxPx: Float? = null,
  val commit: DeckGestureCommit? = null,
)

/**
 * Pure-Kotlin state machine disambiguating 1-finger hardware fader/EQ drags from
 * 2-finger horizontal skip swipes (`FWD`/`BWD`) and 2-finger double-taps (`PLAY`/`PAUSE`).
 */
class DeckGestureTracker(
  val swipeThresholdPx: Float,
  private val flingMinDistancePx: Float,
  private val flingMinVelocityPxPerSec: Float = 900f,
  private val touchSlopPx: Float,
  private val swipeRightIsNext: Boolean = true,
  private val twoFingerLandingWindowMs: Long = 160L,
  private val tapMaxDurationMs: Long = 260L,
  private val doubleTapWindowMs: Long = 380L,
) {
  private enum class Phase {
    IDLE,
    SINGLE_FINGER_TRACKING,
    SINGLE_FINGER_LOCKED,
    TWO_FINGER_ARMED,
    HORIZONTAL_SWIPE,
    VERTICAL_IGNORED,
    AWAITING_ALL_UP,
  }

  private var phase = Phase.IDLE
  private var firstDownMs = 0L
  private var firstDownX = 0f
  private var firstDownY = 0f

  private var twoFingerStartMs = 0L
  private var anchorCentroidX = 0f
  private var anchorCentroidY = 0f
  private var maxTwoFingerTravelSq = 0f
  private var lastCentroidX = 0f
  private var lastSampleMs = 0L
  private var velocityX = 0f
  private var lastDx = 0f
  private var twoFingerIds: Set<Long> = emptySet()

  private var lastCleanTwoFingerTapUpMs = -1L

  fun onPointerFrame(
    pressed: List<DeckPointerSample>,
    timeMs: Long,
  ): DeckGestureStep {
    if (pressed.isEmpty()) {
      return handleAllPointersUp(timeMs)
    }

    if (pressed.size >= 2) {
      val cx = (pressed[0].x + pressed[1].x) * 0.5f
      val cy = (pressed[0].y + pressed[1].y) * 0.5f
      val pairIds = setOf(pressed[0].id, pressed[1].id)

      when (phase) {
        Phase.IDLE -> {
          armTwoFinger(pairIds, cx, cy, timeMs)
          return DeckGestureStep(consumeAll = true)
        }

        Phase.SINGLE_FINGER_TRACKING -> {
          val elapsedSinceFirst = timeMs - firstDownMs
          val firstDriftSq = distSq(pressed[0].x - firstDownX, pressed[0].y - firstDownY)
          val maxPreSecondDrift = (touchSlopPx * 2f) * (touchSlopPx * 2f)
          if (elapsedSinceFirst <= twoFingerLandingWindowMs && firstDriftSq <= maxPreSecondDrift) {
            armTwoFinger(pairIds, cx, cy, timeMs)
            return DeckGestureStep(consumeAll = true)
          }
          // Intentional single-finger slider drag already under way: lock out accidental palm touch.
          phase = Phase.SINGLE_FINGER_LOCKED
          lastCleanTwoFingerTapUpMs = -1L
          return DeckGestureStep(consumeAll = false)
        }

        Phase.SINGLE_FINGER_LOCKED -> return DeckGestureStep(consumeAll = false)

        Phase.TWO_FINGER_ARMED -> {
          if (pairIds != twoFingerIds) {
            // Re-anchor smoothly if pointers shifted
            twoFingerIds = pairIds
            anchorCentroidX = cx
            anchorCentroidY = cy
            lastCentroidX = cx
            lastSampleMs = timeMs
            return DeckGestureStep(consumeAll = true)
          }
          val dx = cx - anchorCentroidX
          val dy = cy - anchorCentroidY
          val travelSq = dx * dx + dy * dy
          if (travelSq > maxTwoFingerTravelSq) maxTwoFingerTravelSq = travelSq
          updateVelocity(cx, timeMs)

          val lockThreshold = touchSlopPx * 0.75f
          if (abs(dx) > lockThreshold && abs(dx) > abs(dy) * 1.25f) {
            phase = Phase.HORIZONTAL_SWIPE
            lastDx = dx
            lastCleanTwoFingerTapUpMs = -1L
            return DeckGestureStep(consumeAll = true, activeSwipeDxPx = dx)
          } else if (abs(dy) > lockThreshold && abs(dy) > abs(dx) * 1.25f) {
            phase = Phase.VERTICAL_IGNORED
            lastCleanTwoFingerTapUpMs = -1L
            return DeckGestureStep(consumeAll = true)
          }
          return DeckGestureStep(consumeAll = true)
        }

        Phase.HORIZONTAL_SWIPE -> {
          val dx = cx - anchorCentroidX
          updateVelocity(cx, timeMs)
          lastDx = dx
          return DeckGestureStep(consumeAll = true, activeSwipeDxPx = dx)
        }

        Phase.VERTICAL_IGNORED,
        Phase.AWAITING_ALL_UP,
        -> return DeckGestureStep(consumeAll = true)
      }
    }

    // pressed.size == 1
    val single = pressed[0]
    return when (phase) {
      Phase.IDLE -> {
        phase = Phase.SINGLE_FINGER_TRACKING
        firstDownMs = timeMs
        firstDownX = single.x
        firstDownY = single.y
        DeckGestureStep(consumeAll = false)
      }

      Phase.SINGLE_FINGER_TRACKING -> {
        val driftSq = distSq(single.x - firstDownX, single.y - firstDownY)
        if (driftSq > (touchSlopPx * 2f) * (touchSlopPx * 2f)) {
          phase = Phase.SINGLE_FINGER_LOCKED
          lastCleanTwoFingerTapUpMs = -1L
        }
        DeckGestureStep(consumeAll = false)
      }

      Phase.SINGLE_FINGER_LOCKED -> DeckGestureStep(consumeAll = false)

      Phase.TWO_FINGER_ARMED -> {
        // Staggered lift from a 2-finger tap: keep consuming and resolve clean tap once all lift.
        DeckGestureStep(consumeAll = true)
      }

      Phase.HORIZONTAL_SWIPE -> {
        // Finger 1 lifted before finger 2 during swipe commit: resolve once cleanly, then await all up.
        val commit = resolveSwipeCommit()
        phase = Phase.AWAITING_ALL_UP
        DeckGestureStep(consumeAll = true, commit = commit)
      }

      Phase.VERTICAL_IGNORED,
      Phase.AWAITING_ALL_UP,
      -> DeckGestureStep(consumeAll = true)
    }
  }

  fun reset() {
    phase = Phase.IDLE
    firstDownMs = 0L
    firstDownX = 0f
    firstDownY = 0f
    twoFingerStartMs = 0L
    anchorCentroidX = 0f
    anchorCentroidY = 0f
    maxTwoFingerTravelSq = 0f
    lastCentroidX = 0f
    lastSampleMs = 0L
    velocityX = 0f
    lastDx = 0f
    twoFingerIds = emptySet()
    lastCleanTwoFingerTapUpMs = -1L
  }

  private fun armTwoFinger(
    ids: Set<Long>,
    cx: Float,
    cy: Float,
    timeMs: Long,
  ) {
    phase = Phase.TWO_FINGER_ARMED
    twoFingerIds = ids
    twoFingerStartMs = timeMs
    anchorCentroidX = cx
    anchorCentroidY = cy
    maxTwoFingerTravelSq = 0f
    lastCentroidX = cx
    lastSampleMs = timeMs
    velocityX = 0f
    lastDx = 0f
  }

  private fun updateVelocity(
    cx: Float,
    timeMs: Long,
  ) {
    val dtMs = timeMs - lastSampleMs
    if (dtMs > 0L) {
      val instVel = (cx - lastCentroidX) * 1000f / dtMs.toFloat()
      velocityX = if (velocityX == 0f) instVel else velocityX * 0.55f + instVel * 0.45f
      lastCentroidX = cx
      lastSampleMs = timeMs
    }
  }

  private fun handleAllPointersUp(timeMs: Long): DeckGestureStep {
    val commit: DeckGestureCommit? =
      when (phase) {
        Phase.HORIZONTAL_SWIPE -> resolveSwipeCommit()
        Phase.TWO_FINGER_ARMED -> {
          val maxTapTravelSq = (touchSlopPx * 1.5f) * (touchSlopPx * 1.5f)
          val isCleanTap =
            (timeMs - twoFingerStartMs) <= tapMaxDurationMs &&
              maxTwoFingerTravelSq <= maxTapTravelSq
          if (isCleanTap) {
            if (lastCleanTwoFingerTapUpMs >= 0L && (timeMs - lastCleanTwoFingerTapUpMs) <= doubleTapWindowMs) {
              lastCleanTwoFingerTapUpMs = -1L
              DeckGestureCommit.DoubleTapPlayPause
            } else {
              lastCleanTwoFingerTapUpMs = timeMs
              null
            }
          } else {
            lastCleanTwoFingerTapUpMs = -1L
            null
          }
        }
        else -> null
      }

    val wasMultiTouch =
      phase == Phase.TWO_FINGER_ARMED ||
        phase == Phase.HORIZONTAL_SWIPE ||
        phase == Phase.VERTICAL_IGNORED ||
        phase == Phase.AWAITING_ALL_UP
    phase = Phase.IDLE
    twoFingerIds = emptySet()
    lastDx = 0f
    velocityX = 0f
    return DeckGestureStep(consumeAll = wasMultiTouch, commit = commit)
  }

  private fun resolveSwipeCommit(): DeckGestureCommit {
    val distanceQualified = abs(lastDx) >= swipeThresholdPx
    val flingQualified =
      abs(lastDx) >= flingMinDistancePx &&
        abs(velocityX) >= flingMinVelocityPxPerSec &&
        (lastDx * velocityX > 0f)
    if (!distanceQualified && !flingQualified) {
      return DeckGestureCommit.SwipeCancelled
    }
    val goRight = lastDx > 0f
    val isNext = if (swipeRightIsNext) goRight else !goRight
    return if (isNext) DeckGestureCommit.SwipeNext else DeckGestureCommit.SwipePrev
  }

  private fun distSq(dx: Float, dy: Float): Float = dx * dx + dy * dy
}

fun Modifier.deckTwoFingerGestures(
  enabled: Boolean,
  onSwipeProgress: (dxPx: Float, thresholdPx: Float) -> Unit,
  onSwipeCommitNext: () -> Unit,
  onSwipeCommitPrev: () -> Unit,
  onSwipeCancelled: () -> Unit,
  onDoubleTapPlayPause: () -> Unit,
): Modifier {
  if (!enabled) return this
  return this.pointerInput(enabled) {
    val thresholdPx = 48.dp.toPx()
    val flingMinDistancePx = 24.dp.toPx()
    val tracker =
      DeckGestureTracker(
        swipeThresholdPx = thresholdPx,
        flingMinDistancePx = flingMinDistancePx,
        touchSlopPx = viewConfiguration.touchSlop,
        doubleTapWindowMs = viewConfiguration.doubleTapTimeoutMillis.coerceAtLeast(320L),
      )

    awaitPointerEventScope {
      var prevPressedCount = 0
      while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val pressed =
          event.changes
            .filter { it.pressed }
            .map { DeckPointerSample(id = it.id.value, x = it.position.x, y = it.position.y) }
        val timeMs = event.changes.firstOrNull()?.uptimeMillis ?: System.currentTimeMillis()
        val step = tracker.onPointerFrame(pressed = pressed, timeMs = timeMs)

        if (step.consumeAll || (prevPressedCount >= 2 && pressed.isNotEmpty())) {
          event.changes.forEach { it.consume() }
        }
        prevPressedCount = pressed.size

        step.activeSwipeDxPx?.let { dx ->
          onSwipeProgress(dx, thresholdPx)
        }
        when (step.commit) {
          DeckGestureCommit.SwipeNext -> onSwipeCommitNext()
          DeckGestureCommit.SwipePrev -> onSwipeCommitPrev()
          DeckGestureCommit.SwipeCancelled -> onSwipeCancelled()
          DeckGestureCommit.DoubleTapPlayPause -> onDoubleTapPlayPause()
          null -> Unit
        }
      }
    }
  }
}
