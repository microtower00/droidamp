package com.droidamp.player.audio.audiophile

import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.storage.LibraryCacheStorage
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoudnessScanCoordinatorTest {

  private class InMemoryCacheStorage : LibraryCacheStorage {
    private val map = HashMap<String, String>()
    override fun readText(key: String): String? = map[key]
    override fun writeText(key: String, content: String) { map[key] = content }
    override fun delete(key: String) { map.remove(key) }
  }

  private fun track(id: Int, album: String = "Album A") = AudioTrack(
    id = "t$id",
    uriString = "file:///music/$id.flac",
    title = "Track $id",
    artist = "Artist",
    album = album,
    fileName = "$id.flac",
    folderPath = "/music",
    durationMs = 180_000L,
  )

  @Test
  fun smartQueuePreScanOrdersUpcomingTracksFirstBeforeEarlierTracks() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val scannedUris = CopyOnWriteArrayList<String>()
    val scanner = object : PcmTrackLoudnessScanner {
      override suspend fun scanTrack(track: AudioTrack): LoudnessScanOutcome {
        scannedUris.add(track.uriString)
        val power = 0.01
        return LoudnessScanOutcome.Success(
          EbuR128Analyzer.LoudnessResult(
            integratedLufs = -11.0 - scannedUris.size,
            replayGainDb = (-7.0 + scannedUris.size).toFloat(),
            truePeakLinear = 0.95f,
            truePeakDb = -0.45f,
            sampleRateHz = 44_100,
            totalFrames = 44_100L,
            subBlockEnergies = DoubleArray(8) { power },
          ),
        )
      }
    }
    val cache = LoudnessMetadataCache(InMemoryCacheStorage())
    val coordinator = LoudnessScanCoordinator(this, scanner, cache, ioDispatcher = dispatcher)

    val queue = listOf(track(0), track(1), track(2), track(3))
    coordinator.onQueueUpdated(
      queueTracks = queue,
      currentIndex = 1,
      replayGainMode = ReplayGainMode.TRACK,
      smartQueueScanEnabled = true,
    )
    advanceUntilIdle()

    // Expected order: upcoming (2, 3), then current (1), then earlier (0).
    assertEquals(
      listOf("file:///music/2.flac", "file:///music/3.flac", "file:///music/1.flac", "file:///music/0.flac"),
      scannedUris,
    )
    assertEquals(4, cache.cachedCount.value)
    assertNotNull(coordinator.lookupReplayGain(track(2)).trackGainDb)
  }

  @Test
  fun libraryScanComputesAlbumGainAcrossSharedAlbumTracks() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val scanner = object : PcmTrackLoudnessScanner {
      override suspend fun scanTrack(track: AudioTrack): LoudnessScanOutcome {
        val isFirst = track.id == "t1"
        val subPower = if (isFirst) 0.1 else 0.025
        val lufs = if (isFirst) -10.691 else -16.711
        return LoudnessScanOutcome.Success(
          EbuR128Analyzer.LoudnessResult(
            integratedLufs = lufs,
            replayGainDb = (-18.0 - lufs).toFloat(),
            truePeakLinear = if (isFirst) 0.98f else 0.70f,
            truePeakDb = -0.2f,
            sampleRateHz = 48_000,
            totalFrames = 48_000L,
            subBlockEnergies = DoubleArray(10) { subPower },
          ),
        )
      }
    }
    val cache = LoudnessMetadataCache(InMemoryCacheStorage())
    val coordinator = LoudnessScanCoordinator(this, scanner, cache, ioDispatcher = dispatcher)

    coordinator.startLibraryScan(listOf(track(1, "Twin"), track(2, "Twin")))
    advanceUntilIdle()

    val e1 = cache.get("file:///music/1.flac")!!
    val e2 = cache.get("file:///music/2.flac")!!
    assertNotNull(e1.albumGainDb)
    assertNotNull(e2.albumGainDb)
    assertEquals(e1.albumGainDb!!, e2.albumGainDb!!, 1e-4f)
    assertEquals(0.98f, e2.albumPeak!!, 1e-4f)
  }
}
