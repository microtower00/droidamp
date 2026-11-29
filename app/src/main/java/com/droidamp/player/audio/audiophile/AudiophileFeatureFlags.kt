package com.droidamp.player.audio.audiophile

/**
 * Compile-time modularity switchboard for Milestone 7 Audiophile Engine pillars.
 * Flipping any flag to `false` cleanly disables that feature's DSP routing,
 * background workers, and UI controls without affecting core Winamp playback.
 */
object AudiophileFeatureFlags {
  const val ENABLE_FLOAT_PIPELINE: Boolean = true
  const val ENABLE_SOFT_KNEE_LIMITER: Boolean = true
  const val ENABLE_OUTPUT_DITHER: Boolean = true
  const val ENABLE_TRUE_PEAK_METERING: Boolean = true
  const val ENABLE_PARAMETRIC_EQ: Boolean = true
  const val ENABLE_PER_DEVICE_PROFILES: Boolean = true
  const val ENABLE_BS2B_CROSSFEED: Boolean = true
  const val ENABLE_EBU_R128_SCANNER: Boolean = true
  const val ENABLE_USB_BIT_PERFECT: Boolean = true
  const val ENABLE_SIGNAL_PATH_INSPECTOR: Boolean = true
}
