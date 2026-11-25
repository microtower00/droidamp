package com.droidamp.player.interop

import com.droidamp.player.domain.contract.PlaylistFileCodec
import com.droidamp.player.domain.model.AudioTrack
import java.util.TreeMap

class WinampPlaylistCodec : PlaylistFileCodec {
  override fun parseM3u(content: String): List<String> {
    val len = content.length
    var pos = if (len > 0 && content[0] == '\uFEFF') 1 else 0
    val entries = ArrayList<String>((len / 48).coerceAtLeast(16))

    while (pos < len) {
      val lineStart = pos
      var lineEnd = pos
      while (lineEnd < len && content[lineEnd] != '\n' && content[lineEnd] != '\r') {
        lineEnd++
      }
      pos = lineEnd
      if (pos < len && content[pos] == '\r') pos++
      if (pos < len && content[pos] == '\n') pos++

      var s = lineStart
      var e = lineEnd
      while (s < e && content[s].isWhitespace()) s++
      while (e > s && content[e - 1].isWhitespace()) e--
      if (s >= e || content[s] == '#') continue

      entries.add(sliceReplaceBackslash(content, s, e))
    }
    return entries
  }

  override fun encodeM3u8(tracks: List<AudioTrack>): String =
    buildString((tracks.size * 96 + 16).coerceAtLeast(32)) {
      append("#EXTM3U\n")
      for (i in tracks.indices) {
        val track = tracks[i]
        val durationSec = if (track.durationMs >= 0L) track.durationMs / 1000L else -1L
        append("#EXTINF:").append(durationSec).append(',')
        appendSanitizedTitle(this, track.displayLabel)
        append('\n')
        appendTrackEntry(this, track)
        append('\n')
      }
    }

  override fun parsePls(content: String): List<String> {
    val len = content.length
    var pos = if (len > 0 && content[0] == '\uFEFF') 1 else 0
    val sequential = ArrayList<String>((len / 96).coerceAtLeast(16))
    var sparseMap: TreeMap<Int, String>? = null
    var seenSectionHeader = false
    var inPlaylistSection = false

    while (pos < len) {
      val lineStart = pos
      var lineEnd = pos
      while (lineEnd < len && content[lineEnd] != '\n' && content[lineEnd] != '\r') {
        lineEnd++
      }
      pos = lineEnd
      if (pos < len && content[pos] == '\r') pos++
      if (pos < len && content[pos] == '\n') pos++

      var s = lineStart
      var e = lineEnd
      while (s < e && content[s].isWhitespace()) s++
      while (e > s && content[e - 1].isWhitespace()) e--
      if (s >= e || content[s] == ';' || content[s] == '#') continue

      if (content[s] == '[' && content[e - 1] == ']') {
        seenSectionHeader = true
        var secStart = s + 1
        var secEnd = e - 1
        while (secStart < secEnd && content[secStart].isWhitespace()) secStart++
        while (secEnd > secStart && content[secEnd - 1].isWhitespace()) secEnd--
        inPlaylistSection =
          (secEnd - secStart) == 8 && content.regionMatches(secStart, "playlist", 0, 8, ignoreCase = true)
        continue
      }

      if (seenSectionHeader && !inPlaylistSection) continue

      if (e - s < 6 || !content.regionMatches(s, "file", 0, 4, ignoreCase = true)) continue
      var cursor = s + 4
      val digitsStart = cursor
      while (cursor < e && content[cursor] in '0'..'9') cursor++
      if (cursor == digitsStart) continue
      val entryNumber = parsePositiveIntOrNull(content, digitsStart, cursor) ?: continue

      while (cursor < e && content[cursor].isWhitespace()) cursor++
      if (cursor >= e || content[cursor] != '=') continue
      cursor++
      while (cursor < e && content[cursor].isWhitespace()) cursor++
      val valStart = cursor
      val valEnd = e
      if (valStart >= valEnd) continue

      val entryPath = sliceReplaceBackslash(content, valStart, valEnd)
      val map = sparseMap
      if (map != null) {
        map[entryNumber] = entryPath
      } else if (entryNumber == sequential.size + 1) {
        sequential.add(entryPath)
      } else if (entryNumber <= sequential.size) {
        sequential[entryNumber - 1] = entryPath
      } else {
        val promoted = TreeMap<Int, String>()
        for (idx in sequential.indices) {
          promoted[idx + 1] = sequential[idx]
        }
        promoted[entryNumber] = entryPath
        sparseMap = promoted
      }
    }

    return sparseMap?.values?.toList() ?: sequential
  }

  override fun encodePls(tracks: List<AudioTrack>): String =
    buildString((tracks.size * 128 + 48).coerceAtLeast(64)) {
      append("[playlist]\n")
      for (index in tracks.indices) {
        val track = tracks[index]
        val n = index + 1
        val durationSec = if (track.durationMs >= 0L) track.durationMs / 1000L else -1L
        append("File").append(n).append('=')
        appendTrackEntry(this, track)
        append('\n')
        append("Title").append(n).append('=')
        appendSanitizedTitle(this, track.displayLabel)
        append('\n')
        append("Length").append(n).append('=').append(durationSec).append('\n')
      }
      append("NumberOfEntries=").append(tracks.size).append('\n')
      append("Version=2\n")
    }

  override fun resolveEntryPath(rawEntry: String, playlistFolderPath: String): String {
    val entry = rawEntry.trim().replace('\\', '/')
    if (entry.isEmpty()) return ""

    // URI pass-through (content://, file://, http://, etc.)
    if (URI_SCHEME_REGEX.matches(entry)) {
      return entry
    }

    // Windows drive absolute path (e.g. C:/Music/song.mp3)
    if (WINDOWS_DRIVE_ABS_REGEX.matches(entry)) {
      val drivePrefix = entry.substring(0, 3) // e.g. "C:/"
      val collapsed = collapseSegments(entry.substring(3), clampAtRoot = true)
      return drivePrefix + collapsed
    }

    // POSIX absolute path (e.g. /storage/emulated/0/Music/song.mp3)
    if (entry.startsWith('/')) {
      val collapsed = collapseSegments(entry.substring(1), clampAtRoot = true)
      return "/$collapsed"
    }

    // Relative entry: resolve against playlistFolderPath
    val rawBase = playlistFolderPath.trim().replace('\\', '/')
    if (rawBase.isEmpty()) {
      return collapseSegments(entry, clampAtRoot = false)
    }

    if (URI_SCHEME_REGEX.matches(rawBase)) {
      if (rawBase.startsWith("content://", ignoreCase = true)) {
        return resolveContentUriEntry(rawBase, entry)
      }
      val schemeEnd = rawBase.indexOf("://") + 3
      val firstSlashAfterAuthority = rawBase.indexOf('/', startIndex = schemeEnd)
      return if (firstSlashAfterAuthority >= 0) {
        val prefix = rawBase.substring(0, firstSlashAfterAuthority + 1)
        val basePath = rawBase.substring(firstSlashAfterAuthority + 1).trimEnd('/')
        val combined = if (basePath.isEmpty()) entry else "$basePath/$entry"
        prefix + collapseSegments(combined, clampAtRoot = true)
      } else {
        "$rawBase/${collapseSegments(entry, clampAtRoot = true)}"
      }
    }

    val base = rawBase.trimEnd('/')
    if (WINDOWS_DRIVE_BASE_REGEX.matches(base)) {
      val drivePrefix = base.substring(0, 2) + "/"
      val basePath = if (base.length > 3) base.substring(3) else ""
      val combined = if (basePath.isEmpty()) entry else "$basePath/$entry"
      return drivePrefix + collapseSegments(combined, clampAtRoot = true)
    }

    if (rawBase.startsWith('/')) {
      val basePath = rawBase.trim('/')
      val combined = if (basePath.isEmpty()) entry else "$basePath/$entry"
      return "/${collapseSegments(combined, clampAtRoot = true)}"
    }

    return collapseSegments("$base/$entry", clampAtRoot = false)
  }

  private fun resolveContentUriEntry(base: String, entry: String): String {
    val schemeEnd = base.indexOf("://") + 3
    val firstSlashAfterAuthority = base.indexOf('/', startIndex = schemeEnd)
    if (firstSlashAfterAuthority < 0) {
      return "$base/${collapseSegments(entry, clampAtRoot = true)}"
    }

    val docMarkerIdx = base.indexOf("/document/", startIndex = firstSlashAfterAuthority)
    if (docMarkerIdx >= 0) {
      val prefixEnd = docMarkerIdx + "/document/".length
      return resolveSafSpec(base.substring(0, prefixEnd), base.substring(prefixEnd), entry)
    }

    val treeMarkerIdx = base.indexOf("/tree/", startIndex = firstSlashAfterAuthority)
    if (treeMarkerIdx >= 0) {
      val prefixEnd = treeMarkerIdx + "/tree/".length
      return resolveSafSpec(base.substring(0, prefixEnd), base.substring(prefixEnd), entry)
    }

    val prefix = base.substring(0, firstSlashAfterAuthority + 1)
    val basePath = base.substring(firstSlashAfterAuthority + 1).trimEnd('/')
    val combined = if (basePath.isEmpty()) entry else "$basePath/$entry"
    return prefix + collapseSegments(combined, clampAtRoot = true)
  }

  private fun resolveSafSpec(prefix: String, spec: String, entry: String): String {
    val separator =
      when {
        spec.contains("%2F") -> "%2F"
        spec.contains("%2f") -> "%2f"
        spec.contains("%3A") && !spec.contains('/') -> "%2F"
        spec.contains("%3a") && !spec.contains('/') -> "%2f"
        else -> "/"
      }

    val specSegments = spec.split(SAF_SEGMENT_SPLIT_REGEX).filter { it.isNotEmpty() }
    val rootSegment = specSegments.firstOrNull().orEmpty()
    val baseSubSegments = if (specSegments.size > 1) specSegments.drop(1) else emptyList()
    val collapsed = collapseSegmentList(baseSubSegments + entry.split('/'), clampAtRoot = true)

    if (rootSegment.isEmpty()) {
      return prefix + collapsed.joinToString(separator)
    }
    if (collapsed.isEmpty()) {
      return prefix + rootSegment
    }
    return if (rootSegment.endsWith(':') || rootSegment.endsWith("%3A", ignoreCase = true)) {
      prefix + rootSegment + collapsed.joinToString(separator)
    } else {
      prefix + rootSegment + separator + collapsed.joinToString(separator)
    }
  }

  private fun sliceReplaceBackslash(
    content: String,
    start: Int,
    end: Int,
  ): String {
    var hasBackslash = false
    for (i in start until end) {
      if (content[i] == '\\') {
        hasBackslash = true
        break
      }
    }
    if (!hasBackslash) return content.substring(start, end)
    val sb = StringBuilder(end - start)
    for (i in start until end) {
      val ch = content[i]
      sb.append(if (ch == '\\') '/' else ch)
    }
    return sb.toString()
  }

  private fun parsePositiveIntOrNull(
    raw: String,
    start: Int,
    end: Int,
  ): Int? {
    if (start >= end) return null
    if (end - start > 9) {
      return raw.substring(start, end).toIntOrNull()?.takeIf { it >= 1 }
    }
    var value = 0
    for (i in start until end) {
      value = value * 10 + (raw[i] - '0')
    }
    return if (value >= 1) value else null
  }

  private fun appendTrackEntry(
    out: StringBuilder,
    track: AudioTrack,
  ) {
    val startIdx = out.length
    appendSanitizedPath(out, track.uriString)
    if (out.length > startIdx) return

    val folderStart = out.length
    appendSanitizedPath(out, track.folderPath)
    val folderLen = out.length - folderStart
    val isOnlySlash =
      folderLen > 0 && out[folderStart] == '/' &&
        (folderStart until out.length).all { out[it] == '/' }
    if (isOnlySlash) {
      out.setLength(folderStart)
      out.append('/')
      appendSanitizedPathTrimStartSlash(out, track.fileName)
      return
    }
    while (out.length > folderStart && out[out.length - 1] == '/') {
      out.setLength(out.length - 1)
    }
    val cleanFolderLen = out.length - folderStart
    val fileStart = out.length
    appendSanitizedPathTrimStartSlash(out, track.fileName)
    val fileLen = out.length - fileStart
    if (cleanFolderLen > 0 && fileLen > 0) {
      out.insert(fileStart, '/')
    }
  }

  private fun appendSanitizedPath(
    out: StringBuilder,
    raw: String,
  ) {
    val len = raw.length
    var s = 0
    while (s < len && (raw[s] == '\r' || raw[s] == '\n' || raw[s].isWhitespace())) s++
    var e = len
    while (e > s && (raw[e - 1] == '\r' || raw[e - 1] == '\n' || raw[e - 1].isWhitespace())) e--
    for (i in s until e) {
      val ch = raw[i]
      if (ch != '\r' && ch != '\n') {
        out.append(if (ch == '\\') '/' else ch)
      }
    }
  }

  private fun appendSanitizedPathTrimStartSlash(
    out: StringBuilder,
    raw: String,
  ) {
    val startIdx = out.length
    appendSanitizedPath(out, raw)
    var leadingSlashes = 0
    while (startIdx + leadingSlashes < out.length && out[startIdx + leadingSlashes] == '/') {
      leadingSlashes++
    }
    if (leadingSlashes > 0) {
      out.delete(startIdx, startIdx + leadingSlashes)
    }
  }

  private fun appendSanitizedTitle(
    out: StringBuilder,
    raw: String,
  ) {
    val startIdx = out.length
    var prevSpace = true
    for (i in raw.indices) {
      val ch = raw[i]
      val mapped = if (ch == '\r' || ch == '\n') ' ' else ch
      if (mapped == ' ') {
        if (!prevSpace) {
          out.append(' ')
          prevSpace = true
        }
      } else {
        prevSpace = false
        out.append(mapped)
      }
    }
    while (out.length > startIdx && out[out.length - 1].isWhitespace()) {
      out.setLength(out.length - 1)
    }
    var trimStart = 0
    while (startIdx + trimStart < out.length && out[startIdx + trimStart].isWhitespace()) {
      trimStart++
    }
    if (trimStart > 0) {
      out.delete(startIdx, startIdx + trimStart)
    }
  }

  private fun collapseSegments(path: String, clampAtRoot: Boolean): String =
    collapseSegmentList(path.split('/'), clampAtRoot).joinToString("/")

  private fun collapseSegmentList(segments: List<String>, clampAtRoot: Boolean): List<String> {
    val stack = ArrayDeque<String>()
    for (segment in segments) {
      when (segment) {
        "", "." -> Unit
        ".." -> {
          if (stack.isNotEmpty() && stack.last() != "..") {
            stack.removeLast()
          } else if (!clampAtRoot) {
            stack.addLast("..")
          }
        }
        else -> stack.addLast(segment)
      }
    }
    return stack
  }

  private companion object {
    val URI_SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")
    val WINDOWS_DRIVE_ABS_REGEX = Regex("^[a-zA-Z]:/.*")
    val WINDOWS_DRIVE_BASE_REGEX = Regex("^[a-zA-Z]:(?:/.*)?$")
    val SAF_SEGMENT_SPLIT_REGEX = Regex("/|%2[fF]")
  }
}
