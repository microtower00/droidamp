package com.droidamp.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareSlidersTest {

  @Test
  fun computeMagneticDragNorm_tracksLiveFingerFractionEvenWhenStepped() {
    val norm0 = computeMagneticDragNorm(rawNorm = 0f, stepCount = 11, reducedMotion = false)
    val normMid = computeMagneticDragNorm(rawNorm = 0.27f, stepCount = 11, reducedMotion = false)
    val normEnd = computeMagneticDragNorm(rawNorm = 1f, stepCount = 11, reducedMotion = false)

    assertEquals(0f, norm0, 0.0001f)
    assertEquals(1f, normEnd, 0.0001f)
    // Snaps near 3/11 (~0.2727) with slight magnetic yield while moving smoothly across steps
    assertTrue("Expected live magnetic tracking near 0.2727, got $normMid", normMid in 0.25f..0.29f)
    // Reduced motion or unstepped tracks 1:1
    assertEquals(0.27f, computeMagneticDragNorm(rawNorm = 0.27f, stepCount = 0, reducedMotion = false), 0.0001f)
    assertEquals(0.27f, computeMagneticDragNorm(rawNorm = 0.27f, stepCount = 11, reducedMotion = true), 0.0001f)
  }
}
