package com.droidamp.player.audio.service

import android.content.Context
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ChannelMode
import com.droidamp.player.interop.ByteStoreGateway
import com.droidamp.player.interop.FileByteStoreGateway
import com.droidamp.player.skin.wsz.JsonArray
import com.droidamp.player.skin.wsz.JsonElement
import com.droidamp.player.skin.wsz.JsonNumber
import com.droidamp.player.skin.wsz.JsonObject
import com.droidamp.player.skin.wsz.JsonString
import com.droidamp.player.skin.wsz.MinimalJson
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

data class PlaybackSessionSnapshot(
  val queue: List<AudioTrack>,
  val unshuffledQueue: List<AudioTrack>,
  val currentIndex: Int,
  val positionMs: Long,
  val savedAtEpochMs: Long,
) {
  fun sanitized(): PlaybackSessionSnapshot {
    if (queue.isEmpty()) {
      return PlaybackSessionSnapshot(
        queue = emptyList(),
        unshuffledQueue = emptyList(),
        currentIndex = -1,
        positionMs = 0L,
        savedAtEpochMs = savedAtEpochMs.coerceAtLeast(0L),
      )
    }
    val safeIndex = currentIndex.coerceIn(0, queue.lastIndex)
    val trackDurationMs = queue[safeIndex].durationMs
    val rawPos = positionMs.coerceAtLeast(0L)
    val safePos = if (trackDurationMs > 0L) rawPos.coerceAtMost(trackDurationMs) else rawPos
    return copy(
      currentIndex = safeIndex,
      positionMs = safePos,
      savedAtEpochMs = savedAtEpochMs.coerceAtLeast(0L),
    )
  }
}

/**
 * Pure-Kotlin JSON persistence for the active playback queue, unshuffled order, current index,
 * and position (`files/session/active_queue.json`). Never performs synchronous I/O during
 * construction or cold start; all file reads and atomic writes dispatch onto [ioDispatcher].
 */
class PlaybackSessionStore(
  private val gateway: ByteStoreGateway,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val ioMutex = Mutex()

  suspend fun load(): PlaybackSessionSnapshot? =
    ioMutex.withLock {
      loadLocked()
    }

  suspend fun save(snapshot: PlaybackSessionSnapshot) {
    ioMutex.withLock {
      val clean = snapshot.sanitized()
      if (clean.queue.isEmpty()) {
        withContext(ioDispatcher) {
          gateway.delete(SESSION_FILE_NAME)
        }
        return@withLock
      }
      val encoded = encodeJson(clean).toByteArray(Charsets.UTF_8)
      withContext(ioDispatcher) {
        gateway.writeBytes(SESSION_FILE_NAME, encoded)
      }
    }
  }

  suspend fun clear() {
    ioMutex.withLock {
      withContext(ioDispatcher) {
        gateway.delete(SESSION_FILE_NAME)
      }
    }
  }

  suspend fun updatePositionAndIndexIfMatching(
    trackId: String,
    currentIndex: Int,
    positionMs: Long,
    savedAtEpochMs: Long,
  ) {
    ioMutex.withLock {
      val existing = loadLocked() ?: return@withLock
      val matchedIdx =
        when {
          currentIndex in existing.queue.indices && existing.queue[currentIndex].id == trackId ->
            currentIndex
          else -> existing.queue.indexOfFirst { it.id == trackId }
        }
      if (matchedIdx !in existing.queue.indices) return@withLock
      val updated =
        existing.copy(
          currentIndex = matchedIdx,
          positionMs = positionMs.coerceAtLeast(0L),
          savedAtEpochMs = savedAtEpochMs.coerceAtLeast(0L),
        ).sanitized()
      val encoded = encodeJson(updated).toByteArray(Charsets.UTF_8)
      withContext(ioDispatcher) {
        gateway.writeBytes(SESSION_FILE_NAME, encoded)
      }
    }
  }

  private suspend fun loadLocked(): PlaybackSessionSnapshot? {
    val bytes =
      withContext(ioDispatcher) {
        gateway.readBytes(SESSION_FILE_NAME)
      } ?: return null
    if (bytes.isEmpty()) return null
    return decodeJson(bytes.toString(Charsets.UTF_8))
  }

  companion object {
    const val SESSION_DIR_NAME = "session"
    const val SESSION_FILE_NAME = "active_queue.json"
    private const val SCHEMA_VERSION = 1

    private val sharedInstancesLock = Any()
    private val sharedInstances = HashMap<String, PlaybackSessionStore>()

    fun create(context: Context): PlaybackSessionStore =
      forDirectory(File(context.applicationContext.filesDir, SESSION_DIR_NAME))

    internal fun forDirectory(dir: File): PlaybackSessionStore {
      val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
      return synchronized(sharedInstancesLock) {
        sharedInstances.getOrPut(key) {
          PlaybackSessionStore(
            gateway = FileByteStoreGateway { dir },
          )
        }
      }
    }

    internal fun encodeJson(snapshot: PlaybackSessionSnapshot): String {
      val clean = snapshot.sanitized()
      return buildString(512 + clean.queue.size * 192) {
        append('{')
        append("\"version\":").append(SCHEMA_VERSION)
        append(",\"savedAtEpochMs\":").append(clean.savedAtEpochMs)
        append(",\"currentIndex\":").append(clean.currentIndex)
        append(",\"positionMs\":").append(clean.positionMs)
        append(",\"queue\":")
        appendTrackArray(clean.queue)
        append(",\"unshuffledQueue\":")
        appendTrackArray(clean.unshuffledQueue)
        append('}')
      }
    }

    internal fun decodeJson(raw: String): PlaybackSessionSnapshot? {
      val root = runCatching { MinimalJson.parseObject(raw) }.getOrNull() ?: return null
      val version = (root["version"] as? JsonNumber)?.toStrictIntOrNull() ?: return null
      if (version != SCHEMA_VERSION) return null
      val queueArray = root["queue"] as? JsonArray ?: return null
      val queue = queueArray.elements.mapNotNull(::decodeTrack)
      if (queue.isEmpty()) return null
      val unshuffledArray = root["unshuffledQueue"] as? JsonArray
      val unshuffled = unshuffledArray?.elements?.mapNotNull(::decodeTrack).orEmpty()
      val currentIndex = (root["currentIndex"] as? JsonNumber)?.toStrictIntOrNull() ?: 0
      val positionMs = (root["positionMs"] as? JsonNumber)?.toStrictLongOrNull() ?: 0L
      val savedAtEpochMs = (root["savedAtEpochMs"] as? JsonNumber)?.toStrictLongOrNull() ?: 0L
      return PlaybackSessionSnapshot(
        queue = queue,
        unshuffledQueue = if (unshuffled.isNotEmpty()) unshuffled else queue,
        currentIndex = currentIndex,
        positionMs = positionMs,
        savedAtEpochMs = savedAtEpochMs,
      ).sanitized()
    }

    private fun StringBuilder.appendTrackArray(tracks: List<AudioTrack>) {
      append('[')
      tracks.forEachIndexed { idx, track ->
        if (idx > 0) append(',')
        appendTrackObject(track)
      }
      append(']')
    }

    private fun StringBuilder.appendTrackObject(track: AudioTrack) {
      append('{')
      appendStringField("id", track.id)
      append(',')
      appendStringField("uriString", track.uriString)
      append(',')
      appendStringField("title", track.title)
      append(',')
      appendStringField("artist", track.artist)
      append(',')
      appendStringField("album", track.album)
      append(',')
      appendStringField("fileName", track.fileName)
      append(',')
      appendStringField("folderPath", track.folderPath)
      append(",\"durationMs\":").append(track.durationMs)
      append(",\"bitrateKbps\":").append(track.bitrateKbps)
      append(",\"sampleRateHz\":").append(track.sampleRateHz)
      append(',')
      appendStringField("channelMode", track.channelMode.name)
      append(",\"bitDepth\":").append(track.bitDepth)
      append(',')
      appendStringField("codecLabel", track.codecLabel)
      append('}')
    }

    private fun decodeTrack(element: JsonElement): AudioTrack? {
      val obj = element as? JsonObject ?: return null
      val id = obj.str("id")?.takeIf { it.isNotEmpty() } ?: return null
      val uriString = obj.str("uriString")?.takeIf { it.isNotEmpty() } ?: return null
      val title = obj.str("title") ?: ""
      val artist = obj.str("artist") ?: ""
      val album = obj.str("album") ?: ""
      val fileName = obj.str("fileName") ?: ""
      val folderPath = obj.str("folderPath") ?: ""
      val durationMs = (obj["durationMs"] as? JsonNumber)?.toStrictLongOrNull()?.coerceAtLeast(0L) ?: 0L
      val bitrateKbps = (obj["bitrateKbps"] as? JsonNumber)?.toStrictIntOrNull()?.coerceAtLeast(0) ?: 320
      val sampleRateHz = (obj["sampleRateHz"] as? JsonNumber)?.toStrictIntOrNull()?.coerceAtLeast(0) ?: 44_100
      val channelMode =
        when (obj.str("channelMode")) {
          ChannelMode.MONO.name -> ChannelMode.MONO
          else -> ChannelMode.STEREO
        }
      val bitDepth = (obj["bitDepth"] as? JsonNumber)?.toStrictIntOrNull()?.coerceAtLeast(0) ?: 0
      val codecLabel = obj.str("codecLabel") ?: ""
      return AudioTrack(
        id = id,
        uriString = uriString,
        title = title,
        artist = artist,
        album = album,
        fileName = fileName,
        folderPath = folderPath,
        durationMs = durationMs,
        bitrateKbps = bitrateKbps,
        sampleRateHz = sampleRateHz,
        channelMode = channelMode,
        bitDepth = bitDepth,
        codecLabel = codecLabel,
      )
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonString)?.value

    private fun StringBuilder.appendStringField(
      key: String,
      value: String,
    ) {
      appendQuoted(key)
      append(':')
      appendQuoted(value)
    }

    private fun StringBuilder.appendQuoted(value: String) {
      append('"')
      for (ch in value) {
        when (ch) {
          '"' -> append("\\\"")
          '\\' -> append("\\\\")
          '\b' -> append("\\b")
          '\u000C' -> append("\\f")
          '\n' -> append("\\n")
          '\r' -> append("\\r")
          '\t' -> append("\\t")
          else -> {
            if (ch.code < 0x20) {
              append("\\u")
              append(ch.code.toString(16).padStart(4, '0'))
            } else {
              append(ch)
            }
          }
        }
      }
      append('"')
    }
  }
}
