package com.droidamp.player.ui.deck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeckGestureTrackerTest {

  private fun createTracker(swipeRightIsNext: Boolean = true): DeckGestureTracker =
    DeckGestureTracker(
      swipeThresholdPx = 120f,
      flingMinDistancePx = 60f,
      flingMinVelocityPxPerSec = 900f,
      touchSlopPx = 20f,
      swipeRightIsNext = swipeRightIsNext,
      twoFingerLandingWindowMs = 160L,
      tapMaxDurationMs = 260L,
      doubleTapWindowMs = 380L,
    )

  @Test
  fun singleFingerSlidersNeverGetConsumedByDeckTracker() {
    val tracker = createTracker()
    val s1 = tracker.onPointerFrame(listOf(DeckPointerSample(1L, 100f, 50f)), 100L)
    val s2 = tracker.onPointerFrame(listOf(DeckPointerSample(1L, 180f, 52f)), 140L)
    val s3 = tracker.onPointerFrame(emptyList(), 180L)

    assertFalse(s1.consumeAll)
    assertFalse(s2.consumeAll)
    assertFalse(s3.consumeAll)
    assertNull(s1.commit)
    assertNull(s2.commit)
    assertNull(s3.commit)
  }

  @Test
  fun intentionalSingleFingerDragLocksOutAccidentalSecondFinger() {
    val tracker = createTracker()
    // Move finger 1 well past 2 * touchSlop (40px) before 2nd finger lands
    tracker.onPointerFrame(listOf(DeckPointerSample(1L, 100f, 50f)), 100L)
    tracker.onPointerFrame(listOf(DeckPointerSample(1L, 165f, 50f)), 130L)
    val secondLands =
      tracker.onPointerFrame(
        listOf(DeckPointerSample(1L, 175f, 50f), DeckPointerSample(2L, 300f, 60f)),
        150L,
      )
    assertFalse(secondLands.consumeAll)
    assertNull(secondLands.commit)
  }

  @Test
  fun twoFingerSwipeRightCommitsNext_andLeftCommitsPrev_withOptionA() {
    val tracker = createTracker(swipeRightIsNext = true)

    // Swipe right >= 120px
    val down =
      tracker.onPointerFrame(
        listOf(DeckPointerSample(1L, 100f, 100f), DeckPointerSample(2L, 160f, 120f)),
        1000L,
      )
    assertTrue(down.consumeAll)

    val move1 =
      tracker.onPointerFrame(
        listOf(DeckPointerSample(1L, 130f, 100f), DeckPointerSample(2L, 190f, 120f)),
        1040L,
      )
    assertEquals(30f, move1.activeSwipeDxPx)

    val move2 =
      tracker.onPointerFrame(
        listOf(DeckPointerSample(1L, 235f, 102f), DeckPointerSample(2L, 295f, 122f)),
        1090L,
      )
    assertEquals(135f, move2.activeSwipeDxPx)

    val release = tracker.onPointerFrame(emptyList(), 1110L)
    assertEquals(DeckGestureCommit.SwipeNext, release.commit)

    // Swipe left <= -120px
    tracker.onPointerFrame(
      listOf(DeckPointerSample(3L, 260f, 100f), DeckPointerSample(4L, 300f, 120f)),
      2000L,
    )
    tracker.onPointerFrame(
      listOf(DeckPointerSample(3L, 120f, 100f), DeckPointerSample(4L, 160f, 120f)),
      2080L,
    )
    val releaseLeft = tracker.onPointerFrame(emptyList(), 2100L)
    assertEquals(DeckGestureCommit.SwipePrev, releaseLeft.commit)
  }

  @Test
  fun fastFlingPastFlingMinDistanceCommitsEvenBelowFullThreshold() {
    val tracker = createTracker()
    tracker.onPointerFrame(
      listOf(DeckPointerSample(1L, 100f, 100f), DeckPointerSample(2L, 140f, 100f)),
      1000L,
    )
    tracker.onPointerFrame(
      listOf(DeckPointerSample(1L, 140f, 100f), DeckPointerSample(2L, 180f, 100f)),
      1020L,
    )
    // 80px in 30ms -> high velocity > 900px/s while < 120px threshold
    tracker.onPointerFrame(
      listOf(DeckPointerSample(1L, 180f, 100f), DeckPointerSample(2L, 220f, 100f)),
      1040L,
    )
    val release = tracker.onPointerFrame(emptyList(), 1050L)
    assertEquals(DeckGestureCommit.SwipeNext, release.commit)
  }

  @Test
  fun slowSubThresholdSwipeCancelsCleanly() {
    val tracker = createTracker()
    tracker.onPointerFrame(
      listOf(DeckPointerSample(1L, 100f, 100f), DeckPointerSample(2L, 140f, 100f)),
      1000L,
    )
    tracker.onPointerFrame(
      listOf(DeckPointerSample(1L, 145f, 100f), DeckPointerSample(2L, 185f, 100f)),
      1400L,
    )
    val release = tracker.onPointerFrame(emptyList(), 1450L)
    assertEquals(DeckGestureCommit.SwipeCancelled, release.commit)
  }

  @Test
  fun verticalTwoFingerDragDoesNotSkipTracks() {
    val tracker = createTracker()
    tracker.onPointerFrame(
      listOf(DeckPointerSample(1L, 100f, 100f), DeckPointerSample(2L, 150f, 100f)),
      1000L,
    )
    tracker.onPointerFrame(
      listOf(DeckPointerSample(1L, 105f, 150f), DeckPointerSample(2L, 155f, 150f)),
      1040L,
    )
    val further =
      tracker.onPointerFrame(
        listOf(DeckPointerSample(1L, 260f, 220f), DeckPointerSample(2L, 310f, 220f)),
        1090L,
      )
    val release = tracker.onPointerFrame(emptyList(), 1110L)
    assertNull(further.activeSwipeDxPx)
    assertNull(release.commit)
  }

  @Test
  fun twoFingerDoubleTapWithinWindowEmitsPlayPause_slowTapDoesNot() {
    val tracker = createTracker()

    // Tap 1 (clean 2-finger tap)
    tracker.onPointerFrame(
      listOf(DeckPointerSample(1L, 100f, 100f), DeckPointerSample(2L, 160f, 110f)),
      1000L,
    )
    val firstUp = tracker.onPointerFrame(emptyList(), 1080L)
    assertNull(firstUp.commit)

    // Tap 2 within 380ms window (with staggered 2 -> 1 -> 0 release)
    tracker.onPointerFrame(
      listOf(DeckPointerSample(3L, 104f, 102f), DeckPointerSample(4L, 164f, 112f)),
      1250L,
    )
    val staggered = tracker.onPointerFrame(listOf(DeckPointerSample(4L, 164f, 112f)), 1310L)
    assertTrue(staggered.consumeAll)
    assertNull(staggered.commit)

    val secondUp = tracker.onPointerFrame(emptyList(), 1320L)
    assertEquals(DeckGestureCommit.DoubleTapPlayPause, secondUp.commit)

    // Slow second tap (> 380ms later) must not fire
    tracker.onPointerFrame(
      listOf(DeckPointerSample(5L, 100f, 100f), DeckPointerSample(6L, 160f, 100f)),
      2000L,
    )
    tracker.onPointerFrame(emptyList(), 2070L)
    tracker.onPointerFrame(
      listOf(DeckPointerSample(7L, 100f, 100f), DeckPointerSample(8L, 160f, 100f)),
      2600L,
    )
    val slowUp = tracker.onPointerFrame(emptyList(), 2660L)
    assertNull(slowUp.commit)
  }
}
