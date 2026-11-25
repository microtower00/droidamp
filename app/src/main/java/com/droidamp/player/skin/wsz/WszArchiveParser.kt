package com.droidamp.player.skin.wsz

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Extracted entries from a Winamp 2.x Legacy or DroidAmp Augmented `.wsz` ZIP archive (`ADR-028`):
 * - [entries]: classic allowlisted `.bmp` / `.txt` files keyed by lowercase basename.
 * - [manifestRawBytes]: optional `droidamp.json` bytes (decoded as UTF-8, BOM-stripped via [manifestJson]).
 * - [sprites]: optional alpha-PNG sprites under `sprites/<name>.png` keyed by normalized lowercase path
 *   (e.g. `"sprites/header_deck.png"`).
 * - [rejectedEntries]: unsafe (`..` traversal) or oversized entry names skipped during parsing.
 */
data class WszArchive(
  val entries: Map<String, ByteArray>,
  val manifestRawBytes: ByteArray? = null,
  val sprites: Map<String, ByteArray> = emptyMap(),
  val rejectedEntries: List<String> = emptyList(),
) {
  fun bytes(fileName: String): ByteArray? = entries[fileName.lowercase(Locale.ROOT)]

  fun text(fileName: String): String? =
    bytes(fileName)?.toString(Charsets.ISO_8859_1)

  fun manifestJson(): String? =
    manifestRawBytes?.toString(Charsets.UTF_8)?.removePrefix("\uFEFF")

  fun spriteBytes(keyOrPath: String): ByteArray? {
    val normalized =
      keyOrPath
        .replace('\\', '/')
        .trim()
        .trim('/')
        .lowercase(Locale.ROOT)
    if (normalized.isEmpty()) return null
    sprites[normalized]?.let { return it }
    if (!normalized.startsWith("sprites/")) {
      sprites["sprites/$normalized"]?.let { return it }
    }
    val baseName = normalized.substringAfterLast('/')
    return sprites["sprites/$baseName"]
  }
}

/**
 * Pure-Kotlin `.wsz` ZIP reader with:
 * - Case-insensitive exact basename matching for classic Winamp `.bmp`/`.txt` entries.
 * - Support for Augmented `.wsz` `droidamp.json` + `sprites/<name>.png` entries (`ADR-028`).
 * - Strict zip-slip rejection (`..` path segments) and zip-bomb byte caps.
 */
object WszArchiveParser {
  val ALLOWED_FILES: Set<String> =
    setOf(
      "main.bmp",
      "cbuttons.bmp",
      "playpaus.bmp",
      "shufrep.bmp",
      "monoster.bmp",
      "nums_ex.bmp",
      "numbers.bmp",
      "volume.bmp",
      "balance.bmp",
      "posbar.bmp",
      "eqmain.bmp",
      "titlebar.bmp",
      "pledit.bmp",
      "viscolor.txt",
      "pledit.txt",
    )

  val PREVIEW_ALLOWED_FILES: Set<String> =
    setOf(
      "main.bmp",
      "titlebar.bmp",
      "nums_ex.bmp",
      "numbers.bmp",
      "viscolor.txt",
      "pledit.txt",
    )

  const val MANIFEST_FILE_NAME = "droidamp.json"
  const val MAX_ENTRY_BYTES = 2 * 1024 * 1024 // 2 MB
  const val MAX_TOTAL_BYTES = 16 * 1024 * 1024 // 16 MB

  fun hasZipMagic(bytes: ByteArray): Boolean =
    bytes.size >= 4 &&
      bytes[0] == 0x50.toByte() &&
      bytes[1] == 0x4B.toByte() &&
      (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte() || bytes[2] == 0x07.toByte())

  fun isSafeEntryPath(rawEntryName: String): Boolean {
    if (rawEntryName.isBlank()) return false
    var hasValidSegment = false
    var pos = 0
    val len = rawEntryName.length
    while (pos < len) {
      var delim = pos
      while (delim < len && rawEntryName[delim] != '/' && rawEntryName[delim] != '\\') {
        delim++
      }
      var s = pos
      var e = delim
      while (s < e && rawEntryName[s].isWhitespace()) s++
      while (e > s && rawEntryName[e - 1].isWhitespace()) e--
      val segLen = e - s
      if (segLen == 2 && rawEntryName[s] == '.' && rawEntryName[s + 1] == '.') {
        return false
      }
      if (segLen > 0 && !(segLen == 1 && rawEntryName[s] == '.')) {
        hasValidSegment = true
      }
      pos = delim + 1
    }
    return hasValidSegment
  }

  fun parse(zipBytes: ByteArray): WszArchive =
    ByteArrayInputStream(zipBytes).use(::parse)

  fun parse(inputStream: InputStream): WszArchive =
    parseInternal(
      inputStream = inputStream,
      allowedClassicFiles = ALLOWED_FILES,
      includeSprites = true,
    )

  fun parseHeaderAndPreviewOnly(zipBytes: ByteArray): WszArchive =
    ByteArrayInputStream(zipBytes).use(::parseHeaderAndPreviewOnly)

  fun parseHeaderAndPreviewOnly(inputStream: InputStream): WszArchive =
    parseInternal(
      inputStream = inputStream,
      allowedClassicFiles = PREVIEW_ALLOWED_FILES,
      includeSprites = false,
    )

  private fun parseInternal(
    inputStream: InputStream,
    allowedClassicFiles: Set<String>,
    includeSprites: Boolean,
  ): WszArchive {
    val classicEntries = LinkedHashMap<String, ByteArray>()
    val spriteEntries = LinkedHashMap<String, ByteArray>()
    val rejected = ArrayList<String>()
    var manifestBytes: ByteArray? = null
    var totalRead = 0L
    val buffer = ByteArray(8192)
    val keyBuilder = StringBuilder(64)

    ZipInputStream(inputStream).use { zis ->
      while (true) {
        val entry = zis.nextEntry ?: break
        try {
          val rawName = entry.name
          if (rawName.isBlank()) {
            rejected.add(rawName)
            continue
          }

          var unsafe = false
          var segCount = 0
          var spritesSegOrdinal = -1
          var spritesCharStart = -1
          var lastSegStart = 0
          var lastSegEnd = 0
          val nameLen = rawName.length
          var pos = 0
          while (pos < nameLen) {
            var delim = pos
            while (delim < nameLen && rawName[delim] != '/' && rawName[delim] != '\\') {
              delim++
            }
            var s = pos
            var e = delim
            while (s < e && rawName[s].isWhitespace()) s++
            while (e > s && rawName[e - 1].isWhitespace()) e--
            val segLen = e - s
            if (segLen == 2 && rawName[s] == '.' && rawName[s + 1] == '.') {
              unsafe = true
              break
            }
            if (segLen > 0 && !(segLen == 1 && rawName[s] == '.')) {
              if (spritesSegOrdinal < 0 &&
                segLen == 7 &&
                rawName.regionMatches(s, "sprites", 0, 7, ignoreCase = true)
              ) {
                spritesSegOrdinal = segCount
                spritesCharStart = s
              }
              lastSegStart = s
              lastSegEnd = e
              segCount++
            }
            pos = delim + 1
          }

          if (unsafe || segCount == 0) {
            rejected.add(rawName)
            continue
          }
          if (entry.isDirectory) continue

          val baseLen = lastSegEnd - lastSegStart
          val targetKind: EntryTarget? =
            if (spritesSegOrdinal >= 0) {
              if (includeSprites &&
                spritesSegOrdinal < segCount - 1 &&
                baseLen >= 4 &&
                rawName.regionMatches(lastSegEnd - 4, ".png", 0, 4, ignoreCase = true)
              ) {
                val relSpriteKey = buildLowerSpriteKey(rawName, spritesCharStart, keyBuilder)
                if (relSpriteKey in spriteEntries) null else EntryTarget.Sprite(relSpriteKey)
              } else {
                null
              }
            } else {
              val baseName = asciiLowerSubstring(rawName, lastSegStart, lastSegEnd, keyBuilder)
              when {
                baseName == MANIFEST_FILE_NAME ->
                  if (manifestBytes != null) null else EntryTarget.Manifest
                baseName in allowedClassicFiles ->
                  if (baseName in classicEntries) null else EntryTarget.Classic(baseName)
                else -> null
              }
            }

          if (targetKind == null) continue

          val declaredSize = entry.size
          val initCap =
            if (declaredSize > 0L) {
              declaredSize.coerceIn(256L, MAX_ENTRY_BYTES.toLong()).toInt()
            } else {
              4096
            }
          val out = ByteArrayOutputStream(initCap)
          var entryBytes = 0
          var overflow = false
          while (true) {
            val n = zis.read(buffer)
            if (n <= 0) break
            entryBytes += n
            totalRead += n
            if (entryBytes > MAX_ENTRY_BYTES || totalRead > MAX_TOTAL_BYTES) {
              overflow = true
              break
            }
            out.write(buffer, 0, n)
          }

          if (overflow) {
            rejected.add(rawName)
            continue
          }

          if (entryBytes > 0 || targetKind == EntryTarget.Manifest) {
            val extracted = out.toByteArray()
            when (targetKind) {
              is EntryTarget.Classic -> if (extracted.isNotEmpty()) classicEntries[targetKind.key] = extracted
              is EntryTarget.Sprite -> if (extracted.isNotEmpty()) spriteEntries[targetKind.key] = extracted
              EntryTarget.Manifest -> if (extracted.isNotEmpty()) manifestBytes = extracted
            }
          }
        } finally {
          zis.closeEntry()
        }
      }
    }

    return WszArchive(
      entries = classicEntries,
      manifestRawBytes = manifestBytes,
      sprites = spriteEntries,
      rejectedEntries = rejected,
    )
  }

  private fun asciiLowerSubstring(
    raw: String,
    start: Int,
    end: Int,
    sb: StringBuilder,
  ): String {
    sb.setLength(0)
    for (i in start until end) {
      val ch = raw[i]
      when {
        ch in 'A'..'Z' -> sb.append((ch.code + 32).toChar())
        ch.code < 128 -> sb.append(ch)
        else -> return raw.substring(start, end).lowercase(Locale.ROOT)
      }
    }
    return sb.toString()
  }

  private fun buildLowerSpriteKey(
    raw: String,
    spritesCharStart: Int,
    sb: StringBuilder,
  ): String {
    sb.setLength(0)
    val len = raw.length
    var pos = spritesCharStart
    var first = true
    while (pos < len) {
      var delim = pos
      while (delim < len && raw[delim] != '/' && raw[delim] != '\\') {
        delim++
      }
      var s = pos
      var e = delim
      while (s < e && raw[s].isWhitespace()) s++
      while (e > s && raw[e - 1].isWhitespace()) e--
      val segLen = e - s
      if (segLen > 0 && !(segLen == 1 && raw[s] == '.')) {
        if (!first) sb.append('/')
        first = false
        for (i in s until e) {
          val ch = raw[i]
          when {
            ch in 'A'..'Z' -> sb.append((ch.code + 32).toChar())
            ch.code < 128 -> sb.append(ch)
            else -> sb.append(ch.lowercaseChar())
          }
        }
      }
      pos = delim + 1
    }
    return sb.toString()
  }

  private sealed interface EntryTarget {
    data class Classic(val key: String) : EntryTarget
    data class Sprite(val key: String) : EntryTarget
    data object Manifest : EntryTarget
  }
}
