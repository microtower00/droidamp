package com.droidamp.player.audio.audiophile

import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.storage.LibraryCacheStorage
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CachedLoudnessEntry(
  val uriString: String,
  val durationMs: Long,
  val trackGainDb: Float,
  val trackPeak: Float,
  val albumGainDb: Float? = null,
  val albumPeak: Float? = null,
  val integratedLufs: Double = -18.0 - trackGainDb,
) {
  fun toReplayGainMetadata(): ReplayGainMetadata =
    ReplayGainMetadata(
      trackGainDb = trackGainDb,
      trackPeak = trackPeak,
      albumGainDb = albumGainDb,
      albumPeak = albumPeak,
    )
}

/**
 * Non-destructive offline sidecar cache for EBU R128 loudness measurements.
 * Stores ReplayGain 2.0 track/album results in a TSV sidecar via [LibraryCacheStorage]
 * without ever modifying or re-tagging user audio files.
 */
class LoudnessMetadataCache(
  private val storage: LibraryCacheStorage,
) {
  private val lock = Any()
  private var loaded = false
  private var dirty = false
  private val entriesByUri = LinkedHashMap<String, CachedLoudnessEntry>()

  private val _cachedCount = MutableStateFlow(0)
  val cachedCount: StateFlow<Int> = _cachedCount.asStateFlow()

  fun ensureLoaded() {
    synchronized(lock) {
      if (loaded) return
      val raw = storage.readText(CACHE_KEY)
      if (!raw.isNullOrBlank()) {
        raw.lineSequence().forEach { line ->
          decodeLine(line)?.let { entry ->
            entriesByUri[entry.uriString] = entry
          }
        }
      }
      loaded = true
      _cachedCount.value = entriesByUri.size
    }
  }

  fun get(uriString: String, expectedDurationMs: Long = -1L): CachedLoudnessEntry? {
    synchronized(lock) {
      ensureLoadedLocked()
      val entry = entriesByUri[uriString] ?: return null
      if (expectedDurationMs > 0L && entry.durationMs > 0L) {
        val diff = kotlin.math.abs(entry.durationMs - expectedDurationMs)
        if (diff > 2_000L) return null
      }
      return entry
    }
  }

  fun contains(uriString: String, expectedDurationMs: Long = -1L): Boolean =
    get(uriString, expectedDurationMs) != null

  fun put(entry: CachedLoudnessEntry) {
    synchronized(lock) {
      ensureLoadedLocked()
      entriesByUri[entry.uriString] = entry
      persistLocked()
      dirty = false
      _cachedCount.value = entriesByUri.size
    }
  }

  fun putDeferred(entry: CachedLoudnessEntry) {
    synchronized(lock) {
      ensureLoadedLocked()
      entriesByUri[entry.uriString] = entry
      dirty = true
      _cachedCount.value = entriesByUri.size
    }
  }

  fun flush() {
    synchronized(lock) {
      if (!dirty) return
      ensureLoadedLocked()
      persistLocked()
      dirty = false
    }
  }

  fun putAll(entries: Collection<CachedLoudnessEntry>) {
    if (entries.isEmpty()) return
    synchronized(lock) {
      ensureLoadedLocked()
      for (entry in entries) {
        entriesByUri[entry.uriString] = entry
      }
      persistLocked()
      dirty = false
      _cachedCount.value = entriesByUri.size
    }
  }

  fun clear() {
    synchronized(lock) {
      entriesByUri.clear()
      loaded = true
      dirty = false
      storage.delete(CACHE_KEY)
      _cachedCount.value = 0
    }
  }

  private fun ensureLoadedLocked() {
    if (!loaded) ensureLoaded()
  }

  private fun persistLocked() {
    val content = buildString(entriesByUri.size * 96) {
      entriesByUri.values.forEach { entry ->
        appendEncodedLine(this, entry)
        append('\n')
      }
    }
    storage.writeText(CACHE_KEY, content)
  }

  private fun appendEncodedLine(
    sb: StringBuilder,
    entry: CachedLoudnessEntry,
  ) {
    sb.append(sanitizeField(entry.uriString))
    sb.append('\t')
    sb.append(entry.durationMs)
    sb.append('\t')
    sb.append(String.format(Locale.US, "%.3f", entry.trackGainDb))
    sb.append('\t')
    sb.append(String.format(Locale.US, "%.6f", entry.trackPeak))
    sb.append('\t')
    entry.albumGainDb?.let { sb.append(String.format(Locale.US, "%.3f", it)) }
    sb.append('\t')
    entry.albumPeak?.let { sb.append(String.format(Locale.US, "%.6f", it)) }
    sb.append('\t')
    sb.append(String.format(Locale.US, "%.3f", entry.integratedLufs))
  }

  private fun decodeLine(line: String): CachedLoudnessEntry? {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return null
    val parts = trimmed.split('\t')
    if (parts.size < 4) return null
    val uri = parts[0]
    val duration = parts[1].toLongOrNull() ?: return null
    val trackGain = parts[2].toFloatOrNull() ?: return null
    val trackPeak = parts[3].toFloatOrNull() ?: return null
    if (!trackGain.isFinite() || !trackPeak.isFinite()) return null
    val albumGain = parts.getOrNull(4)?.takeIf { it.isNotEmpty() }?.toFloatOrNull()
    val albumPeak = parts.getOrNull(5)?.takeIf { it.isNotEmpty() }?.toFloatOrNull()
    val lufs = parts.getOrNull(6)?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
      ?: (EbuR128Analyzer.REPLAYGAIN_2_TARGET_LUFS - trackGain)
    return CachedLoudnessEntry(
      uriString = uri,
      durationMs = duration,
      trackGainDb = trackGain,
      trackPeak = trackPeak.coerceAtLeast(1e-6f),
      albumGainDb = albumGain,
      albumPeak = albumPeak,
      integratedLufs = lufs,
    )
  }

  private fun sanitizeField(value: String): String =
    value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

  companion object {
    const val CACHE_KEY = "loudness_cache.tsv"
  }
}
