package com.droidamp.player.audio.audiophile

import com.droidamp.player.audio.dsp.ReplayGainMetadata
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ReplayGainMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

enum class LoudnessScanMode {
  IDLE,
  SMART_QUEUE,
  LIBRARY,
}

data class LoudnessScanProgress(
  val mode: LoudnessScanMode = LoudnessScanMode.IDLE,
  val isScanning: Boolean = false,
  val currentTrackTitle: String = "",
  val completedCount: Int = 0,
  val totalCount: Int = 0,
  val failedCount: Int = 0,
  val cachedTrackCount: Int = 0,
)

/**
 * Coordinates both background Smart Queue Pre-Scan (automatically analyzing uncached upcoming
 * tracks in the playback queue before they play) and On-Demand Library Loudness Scan (calculating
 * both Track and Album EBU R128 ReplayGain 2.0 values into [LoudnessMetadataCache]).
 */
class LoudnessScanCoordinator(
  private val scope: CoroutineScope,
  private val scanner: PcmTrackLoudnessScanner,
  private val cache: LoudnessMetadataCache,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val _progress = MutableStateFlow(LoudnessScanProgress())
  val progress: StateFlow<LoudnessScanProgress> = _progress.asStateFlow()

  private val _trackCachedEvents = MutableSharedFlow<CachedLoudnessEntry>(extraBufferCapacity = 32)
  val trackCachedEvents: SharedFlow<CachedLoudnessEntry> = _trackCachedEvents.asSharedFlow()

  private var activeScanJob: Job? = null
  @Volatile
  private var libraryScanActive = false

  init {
    scope.launch(ioDispatcher) {
      cache.ensureLoaded()
      _progress.update { current ->
        if (current.isScanning) current else current.copy(cachedTrackCount = cache.cachedCount.value)
      }
    }
  }

  fun lookupReplayGain(track: AudioTrack?): ReplayGainMetadata {
    if (track == null || !AudiophileFeatureFlags.ENABLE_EBU_R128_SCANNER) {
      return ReplayGainMetadata.EMPTY
    }
    return cache.get(track.uriString, track.durationMs)?.toReplayGainMetadata()
      ?: ReplayGainMetadata.EMPTY
  }

  /**
   * Queues uncached tracks from the active playback queue for automatic background EBU R128 analysis
   * ordered so upcoming tracks (`currentIndex + 1..last`, then `0..currentIndex`) are analyzed first.
   * Yields cleanly if an explicit on-demand Library Scan is running.
   */
  fun onQueueUpdated(
    queueTracks: List<AudioTrack>,
    currentIndex: Int,
    replayGainMode: ReplayGainMode,
    smartQueueScanEnabled: Boolean,
  ) {
    if (!AudiophileFeatureFlags.ENABLE_EBU_R128_SCANNER ||
      replayGainMode == ReplayGainMode.OFF ||
      !smartQueueScanEnabled
    ) {
      if (!libraryScanActive) {
        activeScanJob?.cancel()
        activeScanJob = null
        emitIdle()
      }
      return
    }
    if (libraryScanActive) return

    activeScanJob?.cancel()
    activeScanJob = scope.launch(ioDispatcher) {
      cache.ensureLoaded()
      val orderedTracks = buildQueueScanOrder(queueTracks, currentIndex)
      val uncached = orderedTracks.filter { !cache.contains(it.uriString, it.durationMs) }
      if (uncached.isEmpty()) {
        emitIdle()
        return@launch
      }
      runScanPass(
        mode = LoudnessScanMode.SMART_QUEUE,
        tracks = uncached,
        computeAlbumGain = false,
      )
    }
  }

  fun startLibraryScan(allLibraryTracks: List<AudioTrack>) {
    if (!AudiophileFeatureFlags.ENABLE_EBU_R128_SCANNER) return
    activeScanJob?.cancel()
    libraryScanActive = true
    activeScanJob = scope.launch(ioDispatcher) {
      try {
        cache.ensureLoaded()
        val uncached = allLibraryTracks.filter { !cache.contains(it.uriString, it.durationMs) }
        if (uncached.isEmpty()) {
          emitIdle()
          return@launch
        }
        runScanPass(
          mode = LoudnessScanMode.LIBRARY,
          tracks = uncached,
          computeAlbumGain = true,
        )
      } finally {
        libraryScanActive = false
      }
    }
  }

  fun cancelScan() {
    libraryScanActive = false
    activeScanJob?.cancel()
    activeScanJob = null
    emitIdle()
  }

  fun clearCache() {
    scope.launch(ioDispatcher) {
      cache.clear()
      _progress.update { it.copy(cachedTrackCount = 0) }
    }
  }

  private suspend fun runScanPass(
    mode: LoudnessScanMode,
    tracks: List<AudioTrack>,
    computeAlbumGain: Boolean,
  ) {
    var completed = 0
    var failed = 0
    var unsavedCount = 0
    val albumBuckets = LinkedHashMap<String, MutableList<Pair<AudioTrack, EbuR128Analyzer.LoudnessResult>>>()

    try {
      for (track in tracks) {
        _progress.value =
          LoudnessScanProgress(
            mode = mode,
            isScanning = true,
            currentTrackTitle = track.title.ifBlank { track.fileName },
            completedCount = completed,
            totalCount = tracks.size,
            failedCount = failed,
            cachedTrackCount = cache.cachedCount.value,
          )

        when (val outcome = scanner.scanTrack(track)) {
          is LoudnessScanOutcome.Success -> {
            val result = outcome.result
            val entry =
              CachedLoudnessEntry(
                uriString = track.uriString,
                durationMs = track.durationMs,
                trackGainDb = result.replayGainDb,
                trackPeak = result.truePeakLinear,
                integratedLufs = result.integratedLufs,
              )
            cache.putDeferred(entry)
            unsavedCount++
            if (unsavedCount >= FLUSH_BATCH_SIZE) {
              cache.flush()
              unsavedCount = 0
            }
            _trackCachedEvents.tryEmit(entry)

            if (computeAlbumGain) {
              val groupKey = albumGroupKey(track)
              if (groupKey != null) {
                albumBuckets.getOrPut(groupKey) { ArrayList() }.add(track to result)
              }
            }
          }
          is LoudnessScanOutcome.Failed -> failed++
        }
        completed++
        yield()
      }

      if (computeAlbumGain && albumBuckets.isNotEmpty()) {
        val albumEntries = ArrayList<CachedLoudnessEntry>()
        for ((_, bucket) in albumBuckets) {
          if (bucket.size < 2) continue
          val albumLoudness = EbuR128Analyzer.computeAlbumLoudness(bucket.map { it.second }) ?: continue
          for ((track, result) in bucket) {
            albumEntries.add(
              CachedLoudnessEntry(
                uriString = track.uriString,
                durationMs = track.durationMs,
                trackGainDb = result.replayGainDb,
                trackPeak = result.truePeakLinear,
                albumGainDb = albumLoudness.albumGainDb,
                albumPeak = albumLoudness.albumTruePeakLinear,
                integratedLufs = result.integratedLufs,
              ),
            )
          }
        }
        cache.putAll(albumEntries)
        unsavedCount = 0
      }
    } catch (c: CancellationException) {
      throw c
    } finally {
      cache.flush()
      emitIdle()
    }
  }

  private fun buildQueueScanOrder(
    tracks: List<AudioTrack>,
    currentIndex: Int,
  ): List<AudioTrack> {
    if (tracks.isEmpty()) return emptyList()
    val safeIndex = currentIndex.coerceIn(0, tracks.lastIndex)
    val result = ArrayList<AudioTrack>(tracks.size)
    val seenUris = HashSet<String>(tracks.size)
    // Next tracks first, then current track, then earlier tracks in queue.
    for (i in (safeIndex + 1) until tracks.size) {
      val t = tracks[i]
      if (seenUris.add(t.uriString)) result.add(t)
    }
    tracks[safeIndex].let { cur ->
      if (seenUris.add(cur.uriString)) result.add(cur)
    }
    for (i in 0 until safeIndex) {
      val t = tracks[i]
      if (seenUris.add(t.uriString)) result.add(t)
    }
    return result
  }

  private fun albumGroupKey(track: AudioTrack): String? {
    val album = track.album.trim()
    val folder = track.folderPath.trim()
    return when {
      album.isNotEmpty() -> "${folder.lowercase()}::$album"
      folder.isNotEmpty() -> folder.lowercase()
      else -> null
    }
  }

  private fun emitIdle() {
    _progress.value =
      LoudnessScanProgress(
        mode = LoudnessScanMode.IDLE,
        isScanning = false,
        currentTrackTitle = "",
        completedCount = 0,
        totalCount = 0,
        failedCount = 0,
        cachedTrackCount = cache.cachedCount.value,
      )
  }

  companion object {
    const val FLUSH_BATCH_SIZE = 16
  }
}
