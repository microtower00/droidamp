package com.droidamp.player.domain.model

enum class ChannelMode {
  MONO,
  STEREO,
}

data class AudioTrack(
  val id: String,
  val uriString: String,
  val title: String,
  val artist: String,
  val album: String = "",
  val fileName: String,
  val folderPath: String,
  val durationMs: Long,
  val bitrateKbps: Int = 320,
  val sampleRateHz: Int = 44_100,
  val channelMode: ChannelMode = ChannelMode.STEREO,
  val bitDepth: Int = 0,
  val codecLabel: String = "",
) {
  val displayLabel: String
    get() =
      when {
        artist.isNotBlank() && title.isNotBlank() -> "$artist - $title"
        title.isNotBlank() -> title
        else -> fileName.substringBeforeLast('.')
      }

  val sampleRateKhz: Int
    get() = sampleRateHz / 1000

  val sampleRateKhzDisplay: String
    get() =
      when {
        sampleRateHz <= 0 -> "--"
        sampleRateHz % 1000 == 0 -> (sampleRateHz / 1000).toString()
        else -> {
          val tenths = (sampleRateHz + 50) / 100
          "${tenths / 10}.${tenths % 10}"
        }
      }
}

fun formatWinampDuration(durationMs: Long): String {
  val totalSeconds = (durationMs.coerceAtLeast(0L)) / 1000L
  val minutes = totalSeconds / 60L
  val seconds = totalSeconds % 60L
  return buildString(8) {
    if (minutes < 10L) append('0')
    append(minutes)
    append(':')
    if (seconds < 10L) append('0')
    append(seconds)
  }
}
