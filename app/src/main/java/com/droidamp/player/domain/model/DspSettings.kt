package com.droidamp.player.domain.model

enum class ReplayGainMode {
  OFF,
  TRACK,
  ALBUM,
}

enum class OutputDitherMode {
  OFF,
  AUTO_TPDF,
  TPDF_NOISE_SHAPED,
}

enum class UsbDacOutputMode {
  STANDARD,
  NATIVE_RATE_DSP,
  BIT_PERFECT_USB,
}

enum class Bs2bPreset(
  val displayName: String,
  val cutoffHz: Int,
  val feedDb: Float,
) {
  OFF("Off", 700, 4.5f),
  SUBTLE("Subtle", 700, 3.0f),
  CHU_MOY("Chu Moy", 700, 4.5f),
  JAN_MEIER("Jan Meier", 650, 9.5f),
  CUSTOM("Custom", 700, 4.5f),
}

data class DspSettings(
  val gaplessEnabled: Boolean = true,
  val crossfadeSeconds: Int = 0, // 0..12 (0 = off)
  val replayGainMode: ReplayGainMode = ReplayGainMode.OFF,
  val replayGainPreampDb: Float = 0f,
  val replayGainUntaggedPreampDb: Float = DEFAULT_UNTAGGED_PREAMP_DB,
  val replayGainPreventClipping: Boolean = true,
  val smartQueueLoudnessScanEnabled: Boolean = true,
  val limiterEnabled: Boolean = false,
  val outputDitherMode: OutputDitherMode = OutputDitherMode.AUTO_TPDF,
  val bs2bPreset: Bs2bPreset = Bs2bPreset.OFF,
  val bs2bCustomCutoffHz: Int = 700,
  val bs2bCustomFeedDb: Float = 4.5f,
  val bs2bHeadphonesOnly: Boolean = true,
  val usbDacOutputMode: UsbDacOutputMode = UsbDacOutputMode.NATIVE_RATE_DSP,
  val abTrueBypassEnabled: Boolean = false,
  val abBypassLoudnessMatched: Boolean = true,
) {
  fun sanitized(): DspSettings =
    copy(
      crossfadeSeconds = crossfadeSeconds.coerceIn(MIN_CROSSFADE_SECONDS, MAX_CROSSFADE_SECONDS),
      replayGainPreampDb =
        if (replayGainPreampDb.isFinite()) {
          replayGainPreampDb.coerceIn(MIN_REPLAY_GAIN_PREAMP_DB, MAX_REPLAY_GAIN_PREAMP_DB)
        } else {
          0f
        },
      replayGainUntaggedPreampDb =
        if (replayGainUntaggedPreampDb.isFinite()) {
          replayGainUntaggedPreampDb.coerceIn(MIN_UNTAGGED_PREAMP_DB, MAX_UNTAGGED_PREAMP_DB)
        } else {
          DEFAULT_UNTAGGED_PREAMP_DB
        },
      bs2bCustomCutoffHz = bs2bCustomCutoffHz.coerceIn(MIN_BS2B_CUTOFF_HZ, MAX_BS2B_CUTOFF_HZ),
      bs2bCustomFeedDb =
        if (bs2bCustomFeedDb.isFinite()) {
          bs2bCustomFeedDb.coerceIn(MIN_BS2B_FEED_DB, MAX_BS2B_FEED_DB)
        } else {
          DEFAULT_BS2B_FEED_DB
        },
    )

  companion object {
    const val MIN_CROSSFADE_SECONDS = 0
    const val MAX_CROSSFADE_SECONDS = 12
    const val MIN_REPLAY_GAIN_PREAMP_DB = -15f
    const val MAX_REPLAY_GAIN_PREAMP_DB = 15f
    const val DEFAULT_UNTAGGED_PREAMP_DB = -4.0f
    const val MIN_UNTAGGED_PREAMP_DB = -12f
    const val MAX_UNTAGGED_PREAMP_DB = 0f
    const val MIN_BS2B_CUTOFF_HZ = 300
    const val MAX_BS2B_CUTOFF_HZ = 2_000
    const val DEFAULT_BS2B_CUTOFF_HZ = 700
    const val MIN_BS2B_FEED_DB = 1.0f
    const val MAX_BS2B_FEED_DB = 15.0f
    const val DEFAULT_BS2B_FEED_DB = 4.5f
  }
}
