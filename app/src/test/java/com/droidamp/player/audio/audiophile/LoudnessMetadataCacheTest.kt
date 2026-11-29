package com.droidamp.player.audio.audiophile

import com.droidamp.player.storage.FileLibraryCacheStorage
import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LoudnessMetadataCacheTest {

  @Test
  fun persistsAndReloadsTrackAndAlbumReplayGainEntriesSafely() {
    val dir: File = createTempDirectory("loudness-cache-test").toFile()
    try {
      val storage = FileLibraryCacheStorage(dir)
      val cache1 = LoudnessMetadataCache(storage)
      cache1.put(
        CachedLoudnessEntry(
          uriString = "content://tree/abc/track%20one.flac",
          durationMs = 215_000L,
          trackGainDb = -7.45f,
          trackPeak = 0.9942f,
          albumGainDb = -6.80f,
          albumPeak = 1.012f,
          integratedLufs = -10.55,
        ),
      )
      assertEquals(1, cache1.cachedCount.value)

      val cache2 = LoudnessMetadataCache(FileLibraryCacheStorage(dir))
      cache2.ensureLoaded()
      assertEquals(1, cache2.cachedCount.value)

      val loaded = cache2.get("content://tree/abc/track%20one.flac", expectedDurationMs = 215_500L)
      assertNotNull(loaded)
      assertEquals(-7.45f, loaded!!.trackGainDb, 1e-3f)
      assertEquals(0.9942f, loaded.trackPeak, 1e-4f)
      assertEquals(-6.80f, loaded.albumGainDb!!, 1e-3f)
      assertEquals(1.012f, loaded.albumPeak!!, 1e-4f)

      // Duration mismatch (> 2s) invalidates stale cache entry lookup.
      assertNull(cache2.get("content://tree/abc/track%20one.flac", expectedDurationMs = 225_000L))

      cache2.clear()
      assertEquals(0, cache2.cachedCount.value)
      assertNull(cache2.get("content://tree/abc/track%20one.flac"))
    } finally {
      dir.deleteRecursively()
    }
  }
}
