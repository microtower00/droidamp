package com.droidamp.player.interop

import com.droidamp.player.domain.contract.AutoEqPresetResolver
import com.droidamp.player.domain.contract.AutoEqRule
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.EqPreset
import java.util.Locale

class AutoEqMatcher : AutoEqPresetResolver {
  override fun resolveForTrack(
    track: AudioTrack,
    rules: List<AutoEqRule>,
    availablePresets: List<EqPreset>,
  ): EqPreset? {
    if (rules.isEmpty() && availablePresets.isEmpty()) return null

    val normUri = normalizeUriOrPath(track.uriString)
    val normDecodedUri = normalizeUriOrPath(percentDecode(track.uriString))
    val hasDecodedDiff = normDecodedUri != normUri
    val normFolder = normalizeFolderPath(track.folderPath)
    val normFileName = normalizeFileName(track.fileName)
    val normFileStem = normFileName.substringBeforeLast('.')
    val normFullPath =
      when {
        normFolder.isNotEmpty() && normFileName.isNotEmpty() -> "$normFolder/$normFileName"
        normFileName.isNotEmpty() -> normFileName
        else -> ""
      }
    val normTitle = track.title.trim().lowercase(Locale.ROOT)
    val normDisplayLabel = track.displayLabel.trim().lowercase(Locale.ROOT)
    val checkTitles = normTitle.isNotEmpty() || normDisplayLabel.isNotEmpty()

    if (rules.isNotEmpty()) {
      var tier1aDecodedMatch: EqPreset? = null
      var tier1bFullMatch: EqPreset? = null
      var tier1bPartialMatch: EqPreset? = null
      var bestPartialLen = -1
      var tier1cMatch: EqPreset? = null
      var tier1dMatch: EqPreset? = null
      var tier2Match: EqPreset? = null
      var bestFolderRank = 0
      var bestFolderLen = -1
      var tier3Match: EqPreset? = null

      val sb = StringBuilder(96)
      for (i in rules.indices) {
        val rule = rules[i]
        val rawNorm = normalizeUriOrPath(rule.pattern, sb)
        val trimmed = trimOuterSlashes(rawNorm)
        if (trimmed.isEmpty()) continue

        // Tier 1a: Exact URI (highest priority — immediate return on first hit)
        if (normUri.isNotEmpty()) {
          if (rawNorm == normUri) return rule.preset
          if (tier1aDecodedMatch == null && hasDecodedDiff && rawNorm == normDecodedUri) {
            tier1aDecodedMatch = rule.preset
            continue
          }
        }
        if (tier1aDecodedMatch != null) continue

        // Tier 1b: Exact full relative path
        if (tier1bFullMatch == null && normFullPath.isNotEmpty() && trimmed == normFullPath) {
          tier1bFullMatch = rule.preset
        }

        // Tier 1b (partial suffix): only needed if exact full path hasn't matched
        if (tier1bFullMatch == null && trimmed.length > bestPartialLen && '/' in trimmed) {
          val matchesFileName = normFileName.isEmpty() || endsWithSlashSegment(trimmed, normFileName)
          if (matchesFileName) {
            val matchesFullPath = normFullPath.isNotEmpty() && endsWithSlashSegment(normFullPath, trimmed)
            val matchesUri =
              normUri.isNotEmpty() &&
                (endsWithSlashSegment(normUri, trimmed) ||
                  endsWithSlashSegment(normDecodedUri, trimmed) ||
                  endsWithColonSegment(normDecodedUri, trimmed))
            if (matchesFullPath || matchesUri) {
              bestPartialLen = trimmed.length
              tier1bPartialMatch = rule.preset
            }
          }
        }

        if (tier1bPartialMatch == null && tier1bFullMatch == null) {
          // Tier 1c: Exact filename with extension
          if (tier1cMatch == null && normFileName.isNotEmpty() && trimmed == normFileName) {
            tier1cMatch = rule.preset
          }
          // Tier 1d: Exact filename stem without extension
          if (tier1cMatch == null && tier1dMatch == null && normFileStem.isNotEmpty() && trimmed == normFileStem) {
            tier1dMatch = rule.preset
          }
          if (tier1cMatch == null && tier1dMatch == null) {
            // Tier 2: Folder path match
            if (normFolder.isNotEmpty()) {
              val rank =
                when {
                  normFolder == trimmed -> 3
                  endsWithSlashSegment(normFolder, trimmed) -> 2
                  startsWithSegmentSlash(normFolder, trimmed) -> 1
                  else -> 0
                }
              if (rank > bestFolderRank || (rank == bestFolderRank && rank > 0 && trimmed.length > bestFolderLen)) {
                bestFolderRank = rank
                bestFolderLen = trimmed.length
                tier2Match = rule.preset
              }
            }
            // Tier 3: Title / Display label exact match
            if (checkTitles && tier2Match == null && tier3Match == null) {
              val titleKey = rule.pattern.trim().lowercase(Locale.ROOT)
              if ((normTitle.isNotEmpty() && titleKey == normTitle) ||
                (normDisplayLabel.isNotEmpty() && titleKey == normDisplayLabel)
              ) {
                tier3Match = rule.preset
              }
            }
          }
        }
      }

      tier1aDecodedMatch?.let { return it }
      tier1bFullMatch?.let { return it }
      tier1bPartialMatch?.let { return it }
      tier1cMatch?.let { return it }
      tier1dMatch?.let { return it }
      tier2Match?.let { return it }
      tier3Match?.let { return it }
    }

    // Tier 4: Exact folder-leaf match in availablePresets (excluding FLAT and CUSTOM).
    val folderLeaf = normFolder.substringAfterLast('/')
    if (folderLeaf.isNotEmpty()) {
      for (i in availablePresets.indices) {
        val preset = availablePresets[i]
        val presetName = preset.name.trim().lowercase(Locale.ROOT)
        if (presetName != "flat" && presetName != "custom" && presetName == folderLeaf) {
          return preset
        }
      }
    }

    return null
  }

  private fun normalizeFolderPath(raw: String): String =
    trimOuterSlashes(normalizeUriOrPath(raw))

  private fun normalizeFileName(raw: String): String {
    var s = 0
    var e = raw.length
    while (s < e && raw[s].isWhitespace()) s++
    while (e > s && raw[e - 1].isWhitespace()) e--
    var lastSep = s - 1
    for (i in s until e) {
      if (raw[i] == '/' || raw[i] == '\\') lastSep = i
    }
    return raw.substring(lastSep + 1, e).lowercase(Locale.ROOT)
  }

  private fun trimOuterSlashes(s: String): String {
    var start = 0
    var end = s.length
    while (start < end && s[start] == '/') start++
    while (end > start && s[end - 1] == '/') end--
    return if (start == 0 && end == s.length) s else s.substring(start, end)
  }

  private fun endsWithSlashSegment(haystack: String, segment: String): Boolean {
    val diff = haystack.length - segment.length
    return diff > 0 && haystack[diff - 1] == '/' && haystack.endsWith(segment)
  }

  private fun endsWithColonSegment(haystack: String, segment: String): Boolean {
    val diff = haystack.length - segment.length
    return diff > 0 && haystack[diff - 1] == ':' && haystack.endsWith(segment)
  }

  private fun startsWithSegmentSlash(haystack: String, prefix: String): Boolean =
    haystack.length > prefix.length && haystack[prefix.length] == '/' && haystack.startsWith(prefix)

  private fun normalizeUriOrPath(
    raw: String,
    scratch: StringBuilder = StringBuilder(raw.length),
  ): String {
    var s = 0
    var e = raw.length
    while (s < e && raw[s].isWhitespace()) s++
    while (e > s && raw[e - 1].isWhitespace()) e--
    if (s >= e) return ""

    val schemeEnd = findSchemePrefixEnd(raw, s, e)
    scratch.setLength(0)
    var i = s
    if (schemeEnd > 0) {
      while (i < schemeEnd) {
        val ch = raw[i]
        scratch.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
        i++
      }
    }
    var prevSlash = false
    while (i < e) {
      val ch = raw[i]
      if (ch == '/' || ch == '\\') {
        if (!prevSlash) {
          scratch.append('/')
          prevSlash = true
        }
      } else {
        prevSlash = false
        when {
          ch in 'A'..'Z' -> scratch.append((ch.code + 32).toChar())
          ch.code < 128 -> scratch.append(ch)
          else -> scratch.append(ch.lowercaseChar())
        }
      }
      i++
    }
    return scratch.toString()
  }

  private fun findSchemePrefixEnd(
    raw: String,
    start: Int,
    end: Int,
  ): Int {
    val sep = raw.indexOf("://", startIndex = start)
    if (sep < 0 || sep + 3 > end) return -1
    val schemeLen = sep - start
    if (schemeLen < 2) return -1
    val c0 = raw[start]
    if (c0 !in 'a'..'z' && c0 !in 'A'..'Z') return -1
    for (i in start + 1 until sep) {
      val c = raw[i]
      if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9' && c != '+' && c != '.' && c != '-') {
        return -1
      }
    }
    return sep + 3
  }

  private fun percentDecode(raw: String): String {
    if (!raw.contains('%')) return raw
    val bytes = ByteArray(raw.length)
    var byteLen = 0
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
      val ch = raw[i]
      if (ch == '%' && i + 2 < raw.length) {
        val hi = hexDigit(raw[i + 1])
        val lo = hexDigit(raw[i + 2])
        if (hi >= 0 && lo >= 0) {
          bytes[byteLen++] = ((hi shl 4) or lo).toByte()
          i += 3
          continue
        }
      }
      if (byteLen > 0) {
        out.append(bytes.decodeToString(0, byteLen))
        byteLen = 0
      }
      out.append(ch)
      i++
    }
    if (byteLen > 0) {
      out.append(bytes.decodeToString(0, byteLen))
    }
    return out.toString()
  }

  private fun hexDigit(ch: Char): Int =
    when (ch) {
      in '0'..'9' -> ch - '0'
      in 'a'..'f' -> ch - 'a' + 10
      in 'A'..'F' -> ch - 'A' + 10
      else -> -1
    }
}
