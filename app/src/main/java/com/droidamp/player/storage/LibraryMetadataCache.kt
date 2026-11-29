package com.droidamp.player.storage

import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ChannelMode
import com.droidamp.player.domain.model.FolderEntry
import com.droidamp.player.domain.model.StorageBackend
import java.io.File
import java.util.Locale

interface LibraryCacheStorage {
  fun readText(key: String): String?
  fun writeText(key: String, content: String)
  fun delete(key: String)
}

class FileLibraryCacheStorage(
  cacheDirProvider: () -> File,
) : LibraryCacheStorage {
  constructor(cacheDir: File) : this({ cacheDir })

  private val cacheDir: File by lazy(LazyThreadSafetyMode.SYNCHRONIZED, cacheDirProvider)
  override fun readText(key: String): String? {
    val file = File(cacheDir, key)
    if (!file.isFile) return null
    return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
  }

  override fun writeText(
    key: String,
    content: String,
  ) {
    runCatching {
      if (!cacheDir.exists()) {
        cacheDir.mkdirs()
      }
      val tempFile = File(cacheDir, "$key.tmp")
      val targetFile = File(cacheDir, key)
      tempFile.writeText(content, Charsets.UTF_8)
      if (!tempFile.renameTo(targetFile)) {
        targetFile.writeText(content, Charsets.UTF_8)
        tempFile.delete()
      }
    }
  }

  override fun delete(key: String) {
    runCatching {
      File(cacheDir, key).delete()
      File(cacheDir, "$key.tmp").delete()
    }
  }
}

data class CachedLibrarySnapshot(
  val backend: StorageBackend,
  val roots: List<FolderEntry>,
  val tracks: List<AudioTrack>,
  val updatedAtEpochMs: Long = 0L,
)

data class LibraryCacheDiff(
  val addedTracks: List<AudioTrack>,
  val removedTrackUris: Set<String>,
) {
  val hasChanges: Boolean get() = addedTracks.isNotEmpty() || removedTrackUris.isNotEmpty()
}

/**
 * Lightweight local metadata index cache per [StorageBackend] (`ADR-029`).
 *
 * Stores root folder summaries + track metadata in escaped TSV (~1-3 MB for 10k tracks; zero
 * audio duplication) so cold launch and Music Source switches emit cached counts immediately.
 */
class LibraryMetadataCache(
  private val storage: LibraryCacheStorage,
) {
  fun load(backend: StorageBackend): CachedLibrarySnapshot? {
    val raw = storage.readText(cacheKey(backend)) ?: return null
    val len = raw.length
    if (len == 0) return null

    var pos = 0
    var firstLineEnd = 0
    while (firstLineEnd < len && raw[firstLineEnd] != '\n' && raw[firstLineEnd] != '\r') {
      firstLineEnd++
    }
    if (!trimmedRangeEquals(raw, 0, firstLineEnd, CACHE_HEADER)) return null
    pos = firstLineEnd
    if (pos < len && raw[pos] == '\r') pos++
    if (pos < len && raw[pos] == '\n') pos++

    var updatedAt = 0L
    val roots = ArrayList<FolderEntry>()
    val tracks = ArrayList<AudioTrack>((len / 135).coerceAtLeast(16))
    val colStarts = IntArray(16)
    val colEnds = IntArray(16)

    while (pos < len) {
      val lineStart = pos
      var lineEnd = pos
      while (lineEnd < len && raw[lineEnd] != '\n' && raw[lineEnd] != '\r') {
        lineEnd++
      }
      pos = lineEnd
      if (pos < len && raw[pos] == '\r') pos++
      if (pos < len && raw[pos] == '\n') pos++

      if (isBlankRange(raw, lineStart, lineEnd)) continue

      var colCount = 0
      var colStart = lineStart
      var cursor = lineStart
      while (cursor <= lineEnd) {
        if (cursor == lineEnd || raw[cursor] == '\t') {
          if (colCount < colStarts.size) {
            colStarts[colCount] = colStart
            colEnds[colCount] = cursor
          }
          colCount++
          colStart = cursor + 1
        }
        cursor++
      }

      val tagLen = colEnds[0] - colStarts[0]
      when {
        tagLen == ROW_TRACK.length && raw.regionMatches(colStarts[0], ROW_TRACK, 0, ROW_TRACK.length) -> {
          if (colCount >= 11) {
            val id = unescapeSlice(raw, colStarts[1], colEnds[1])
            val uri = unescapeSlice(raw, colStarts[2], colEnds[2])
            if (id.isNotEmpty() && uri.isNotEmpty()) {
              val title = unescapeSlice(raw, colStarts[3], colEnds[3])
              val artist = unescapeSlice(raw, colStarts[4], colEnds[4])
              val album = unescapeSlice(raw, colStarts[5], colEnds[5])
              val fileName = unescapeSlice(raw, colStarts[6], colEnds[6])
              val folderPath = unescapeSlice(raw, colStarts[7], colEnds[7])
              val durationMs = parseLongOrNull(raw, colStarts[8], colEnds[8])?.coerceAtLeast(0L) ?: 0L
              val bitrateKbps = parseIntOrNull(raw, colStarts[9], colEnds[9])?.coerceAtLeast(0) ?: 320
              val sampleRateHz = parseIntOrNull(raw, colStarts[10], colEnds[10])?.coerceAtLeast(0) ?: 44_100
              val channelMode =
                if (colCount >= 12 &&
                  (colEnds[11] - colStarts[11]) == 4 &&
                  raw.regionMatches(colStarts[11], "MONO", 0, 4)
                ) {
                  ChannelMode.MONO
                } else {
                  ChannelMode.STEREO
                }
              tracks.add(
                AudioTrack(
                  id = id,
                  uriString = uri,
                  title = title,
                  artist = artist,
                  album = album,
                  fileName = fileName,
                  folderPath = folderPath,
                  durationMs = durationMs,
                  bitrateKbps = bitrateKbps,
                  sampleRateHz = sampleRateHz,
                  channelMode = channelMode,
                ),
              )
            }
          }
        }
        tagLen == ROW_ROOT.length && raw.regionMatches(colStarts[0], ROW_ROOT, 0, ROW_ROOT.length) -> {
          if (colCount >= 6) {
            val uri = unescapeSlice(raw, colStarts[1], colEnds[1])
            if (uri.isNotEmpty()) {
              val name = unescapeSlice(raw, colStarts[2], colEnds[2])
              val segmentsRaw = unescapeSlice(raw, colStarts[3], colEnds[3])
              val segments = splitNonEmptySlash(segmentsRaw)
              val trackCount = parseIntOrNull(raw, colStarts[4], colEnds[4])?.coerceAtLeast(0) ?: 0
              val subfolderCount = parseIntOrNull(raw, colStarts[5], colEnds[5])?.coerceAtLeast(0) ?: 0
              roots.add(
                FolderEntry(
                  uriString = uri,
                  name = name,
                  pathSegments = segments,
                  trackCount = trackCount,
                  subfolderCount = subfolderCount,
                ),
              )
            }
          }
        }
        tagLen == ROW_TIME.length && raw.regionMatches(colStarts[0], ROW_TIME, 0, ROW_TIME.length) -> {
          if (colCount >= 2) {
            updatedAt = parseLongOrNull(raw, colStarts[1], colEnds[1]) ?: 0L
          }
        }
      }
    }

    return CachedLibrarySnapshot(
      backend = backend,
      roots = roots,
      tracks = tracks,
      updatedAtEpochMs = updatedAt,
    )
  }

  fun save(snapshot: CachedLibrarySnapshot) {
    val estimatedCapacity = (64 + snapshot.roots.size * 96 + snapshot.tracks.size * 160).coerceAtLeast(256)
    val content =
      buildString(estimatedCapacity) {
        append(CACHE_HEADER).append('\n')
        append(ROW_TIME).append('\t').append(snapshot.updatedAtEpochMs).append('\n')
        for (root in snapshot.roots) {
          append(ROW_ROOT).append('\t')
          appendEscaped(root.uriString)
          append('\t')
          appendEscaped(root.name)
          append('\t')
          for (i in root.pathSegments.indices) {
            if (i > 0) append('/')
            appendEscaped(root.pathSegments[i])
          }
          append('\t')
            .append(root.trackCount).append('\t')
            .append(root.subfolderCount).append('\n')
        }
        for (track in snapshot.tracks) {
          append(ROW_TRACK).append('\t')
          appendEscaped(track.id)
          append('\t')
          appendEscaped(track.uriString)
          append('\t')
          appendEscaped(track.title)
          append('\t')
          appendEscaped(track.artist)
          append('\t')
          appendEscaped(track.album)
          append('\t')
          appendEscaped(track.fileName)
          append('\t')
          appendEscaped(track.folderPath)
          append('\t')
            .append(track.durationMs).append('\t')
            .append(track.bitrateKbps).append('\t')
            .append(track.sampleRateHz).append('\t')
            .append(track.channelMode.name).append('\n')
        }
      }
    storage.writeText(cacheKey(snapshot.backend), content)
  }

  fun pruneTrackUri(
    backend: StorageBackend,
    uriString: String,
  ): CachedLibrarySnapshot? {
    val trimmed = uriString.trim()
    val current = load(backend) ?: return null
    val filteredTracks = current.tracks.filterNot { it.uriString == trimmed }
    if (filteredTracks.size == current.tracks.size) return current
    val updated = current.copy(tracks = filteredTracks)
    save(updated)
    return updated
  }

  fun clear(backend: StorageBackend) {
    storage.delete(cacheKey(backend))
  }

  fun computeDiff(
    previous: CachedLibrarySnapshot?,
    fresh: CachedLibrarySnapshot,
  ): LibraryCacheDiff {
    if (previous == null) {
      return LibraryCacheDiff(addedTracks = fresh.tracks, removedTrackUris = emptySet())
    }
    val prevUris = previous.tracks.mapTo(HashSet()) { it.uriString }
    val freshUris = fresh.tracks.mapTo(HashSet()) { it.uriString }
    val added = fresh.tracks.filter { it.uriString !in prevUris }
    val removed = prevUris - freshUris
    return LibraryCacheDiff(addedTracks = added, removedTrackUris = removed)
  }

  private fun cacheKey(backend: StorageBackend): String =
    when (backend) {
      StorageBackend.SAF -> "saf_index.tsv"
      StorageBackend.MEDIA_STORE -> "mediastore_index.tsv"
    }

  private fun StringBuilder.appendEscaped(value: String) {
    var chunkStart = 0
    for (i in value.indices) {
      val replacement =
        when (value[i]) {
          '%' -> "%25"
          '\t' -> "%09"
          '\n' -> "%0A"
          '\r' -> "%0D"
          else -> null
        }
      if (replacement != null) {
        if (i > chunkStart) append(value, chunkStart, i)
        append(replacement)
        chunkStart = i + 1
      }
    }
    if (chunkStart == 0) {
      append(value)
    } else if (chunkStart < value.length) {
      append(value, chunkStart, value.length)
    }
  }

  private fun unescapeSlice(
    raw: String,
    start: Int,
    end: Int,
  ): String {
    var firstPercent = -1
    var i = start
    while (i < end) {
      if (raw[i] == '%') {
        firstPercent = i
        break
      }
      i++
    }
    if (firstPercent < 0) return raw.substring(start, end)

    val out = StringBuilder(end - start)
    if (firstPercent > start) out.append(raw, start, firstPercent)
    var chunkStart = firstPercent
    i = firstPercent
    while (i < end) {
      if (raw[i] == '%' && i + 2 < end) {
        val c1 = raw[i + 1]
        val c2 = raw[i + 2]
        val decodedChar =
          when {
            c1 == '2' && c2 == '5' -> '%'
            c1 == '0' && c2 == '9' -> '\t'
            c1 == '0' && (c2 == 'A' || c2 == 'a') -> '\n'
            c1 == '0' && (c2 == 'D' || c2 == 'd') -> '\r'
            else -> '\u0000'
          }
        if (decodedChar != '\u0000') {
          if (i > chunkStart) out.append(raw, chunkStart, i)
          out.append(decodedChar)
          i += 3
          chunkStart = i
          continue
        }
      }
      i++
    }
    if (chunkStart < end) out.append(raw, chunkStart, end)
    return out.toString()
  }

  private fun trimmedRangeEquals(
    raw: String,
    start: Int,
    end: Int,
    expected: String,
  ): Boolean {
    var s = start
    var e = end
    while (s < e && raw[s].isWhitespace()) s++
    while (e > s && raw[e - 1].isWhitespace()) e--
    return (e - s) == expected.length && raw.regionMatches(s, expected, 0, expected.length)
  }

  private fun isBlankRange(
    raw: String,
    start: Int,
    end: Int,
  ): Boolean {
    for (i in start until end) {
      if (!raw[i].isWhitespace()) return false
    }
    return true
  }

  private fun splitNonEmptySlash(value: String): List<String> {
    if (value.isEmpty()) return emptyList()
    val result = ArrayList<String>()
    var segStart = 0
    val len = value.length
    var i = 0
    while (i <= len) {
      if (i == len || value[i] == '/') {
        if (i > segStart) result.add(value.substring(segStart, i))
        segStart = i + 1
      }
      i++
    }
    return result
  }

  private fun parseLongOrNull(
    raw: String,
    start: Int,
    end: Int,
  ): Long? {
    if (start >= end) return null
    var i = start
    var negative = false
    val first = raw[i]
    if (first == '-') {
      negative = true
      i++
    } else if (first == '+') {
      i++
    }
    if (i >= end) return null
    if (end - i > 18) return raw.substring(start, end).toLongOrNull()
    var result = 0L
    while (i < end) {
      val digit = raw[i] - '0'
      if (digit < 0 || digit > 9) return null
      result = result * 10L + digit
      i++
    }
    return if (negative) -result else result
  }

  private fun parseIntOrNull(
    raw: String,
    start: Int,
    end: Int,
  ): Int? {
    if (start >= end) return null
    var i = start
    var negative = false
    val first = raw[i]
    if (first == '-') {
      negative = true
      i++
    } else if (first == '+') {
      i++
    }
    if (i >= end) return null
    if (end - i > 9) return raw.substring(start, end).toIntOrNull()
    var result = 0
    while (i < end) {
      val digit = raw[i] - '0'
      if (digit < 0 || digit > 9) return null
      result = result * 10 + digit
      i++
    }
    return if (negative) -result else result
  }

  private companion object {
    const val CACHE_HEADER = "DROIDAMP_INDEX\t1"
    const val ROW_TIME = "TIME"
    const val ROW_ROOT = "ROOT"
    const val ROW_TRACK = "TRACK"
  }
}
