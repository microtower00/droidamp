package com.droidamp.player.storage

import android.media.MediaCodecList
import java.util.Locale

/**
 * Pure-Kotlin seam determining whether a given lowercase audio file extension
 * has a viable decoder on the current device.
 */
fun interface AudioDecoderCapabilityChecker {
  fun isExtensionSupported(extLower: String): Boolean
}

/**
 * Default deterministic capability checker treating all recognized extensions as supported
 * so headless JVM unit tests remain device-independent.
 */
object DefaultAllSupportedDecoderChecker : AudioDecoderCapabilityChecker {
  override fun isExtensionSupported(extLower: String): Boolean =
    extLower.lowercase(Locale.ROOT) in StorageSupportedFormats.SUPPORTED_AUDIO_EXTENSIONS
}

object AudioCodecCapabilityRegistry {
  val CORE_MEDIA3_EXTENSIONS: Set<String> =
    setOf(
      "mp3",
      "flac",
      "ogg",
      "oga",
      "opus",
      "wav",
      "m4a",
      "m4b",
      "aac",
      "amr",
      "aiff",
      "aif",
      "alac",
      "mid",
      "midi",
    )

  val EXOTIC_MIME_CANDIDATES: Map<String, Set<String>> =
    mapOf(
      "wv" to setOf("audio/x-wavpack", "audio/wavpack"),
      "ape" to setOf("audio/x-ape", "audio/ape"),
      "tta" to setOf("audio/x-tta", "audio/tta"),
      "dsf" to setOf("audio/dsd", "audio/x-dsd", "audio/x-dsf", "audio/dsf"),
      "dff" to setOf("audio/dsd", "audio/x-dsd", "audio/x-dff", "audio/dff"),
      "wma" to setOf("audio/x-ms-wma", "audio/wma"),
      "spx" to setOf("audio/speex", "audio/x-speex"),
    )

  fun isExtensionSupportedByMimeSet(
    extLower: String,
    supportedAudioMimesLower: Set<String>,
  ): Boolean {
    val clean = extLower.trim().lowercase(Locale.ROOT)
    if (clean in CORE_MEDIA3_EXTENSIONS) return true
    val candidates = EXOTIC_MIME_CANDIDATES[clean] ?: return false
    return candidates.any { it in supportedAudioMimesLower }
  }
}

/**
 * Probes Android's [MediaCodecList] lazily once per process so exotic formats
 * (`.wv`, `.ape`, `.tta`, `.dsf`, `.dff`, `.wma`, `.spx`) lacking OEM platform decoders
 * are excluded cleanly rather than surfacing guaranteed playback errors in the library.
 */
class AndroidMediaCodecDecoderChecker : AudioDecoderCapabilityChecker {
  private val supportedAudioMimesLower: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    runCatching {
      val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
      val mimes = HashSet<String>()
      for (info in codecs) {
        if (info.isEncoder) continue
        for (type in info.supportedTypes) {
          val normalized = type.trim().lowercase(Locale.ROOT)
          if (normalized.startsWith("audio/")) {
            mimes.add(normalized)
          }
        }
      }
      mimes.toSet()
    }.getOrElse { emptySet() }
  }

  override fun isExtensionSupported(extLower: String): Boolean {
    val clean = extLower.trim().lowercase(Locale.ROOT)
    if (clean in AudioCodecCapabilityRegistry.CORE_MEDIA3_EXTENSIONS) return true
    if (clean !in AudioCodecCapabilityRegistry.EXOTIC_MIME_CANDIDATES) return false
    return AudioCodecCapabilityRegistry.isExtensionSupportedByMimeSet(clean, supportedAudioMimesLower)
  }
}
