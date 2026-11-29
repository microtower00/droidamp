package com.droidamp.player.audio.audiophile

import com.droidamp.player.audio.dsp.BiquadFilter
import com.droidamp.player.audio.dsp.BiquadFilterType

data class PeqBand(
  val enabled: Boolean = true,
  val type: BiquadFilterType = BiquadFilterType.PEAKING,
  val frequencyHz: Double = 1000.0,
  val gainDb: Float = 0f,
  val q: Double = BiquadFilter.DEFAULT_Q,
) {
  fun sanitized(): PeqBand =
    copy(
      frequencyHz =
        if (frequencyHz.isFinite()) frequencyHz.coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ) else 1000.0,
      gainDb = if (gainDb.isFinite()) gainDb.coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB) else 0f,
      q = if (q.isFinite()) q.coerceIn(MIN_Q, MAX_Q) else BiquadFilter.DEFAULT_Q,
    )

  companion object {
    const val MIN_FREQ_HZ = 10.0
    const val MAX_FREQ_HZ = 22_000.0
    const val MAX_GAIN_DB = 24f
    const val MIN_Q = 0.1
    const val MAX_Q = 20.0
  }
}

data class PeqProfile(
  val id: String,
  val name: String,
  val preampDb: Float = 0f,
  val bands: List<PeqBand> = emptyList(),
) {
  fun sanitized(): PeqProfile =
    copy(
      id = id.trim(),
      name = name.trim().ifEmpty { "Unnamed PEQ" },
      preampDb = if (preampDb.isFinite()) preampDb.coerceIn(MIN_PREAMP_DB, MAX_PREAMP_DB) else 0f,
      bands = bands.take(MAX_BANDS).map { it.sanitized() },
    )

  companion object {
    const val MAX_BANDS = 24
    const val MIN_PREAMP_DB = -24f
    const val MAX_PREAMP_DB = 12f
  }
}

data class ParametricEqState(
  val enabled: Boolean = false,
  val activeProfileId: String? = null,
  val preampDb: Float = 0f,
  val bands: List<PeqBand> = emptyList(),
) {
  fun sanitized(): ParametricEqState =
    copy(
      activeProfileId = activeProfileId?.trim()?.takeIf { it.isNotEmpty() },
      preampDb =
        if (preampDb.isFinite()) {
          preampDb.coerceIn(PeqProfile.MIN_PREAMP_DB, PeqProfile.MAX_PREAMP_DB)
        } else {
          0f
        },
      bands = bands.take(PeqProfile.MAX_BANDS).map { it.sanitized() },
    )

  companion object {
    val FLAT_OFF = ParametricEqState()
  }
}

data class DeviceAudioBinding(
  val deviceKey: String,
  val deviceDisplayName: String,
  val peqProfileId: String? = null,
  val bs2bPresetName: String? = null,
)
