package com.droidamp.player.audio.service

import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ChannelMode
import com.droidamp.player.interop.ByteStoreGateway
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackSessionStoreTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  private class InMemoryByteStoreGateway : ByteStoreGateway {
    val files = LinkedHashMap<String, ByteArray>()

    override fun readBytes(fileName: String): ByteArray? = files[fileName]

    override fun writeBytes(fileName: String, bytes: ByteArray) {
      files[fileName] = bytes.copyOf()
    }

    override fun delete(fileName: String) {
      files.remove(fileName)
    }
  }

  @Test
  fun saveAndLoadRoundTripsQueueIndexPositionAndSpecialCharacters() = runTest {
    val gateway = InMemoryByteStoreGateway()
    val store = PlaybackSessionStore(gateway, UnconfinedTestDispatcher(testScheduler))
    val track1 =
      AudioTrack(
        id = "track-1",
        uriString = "content://media/external/audio/101?foo=\"bar\"&baz=1",
        title = "Line 1\n\"Quoted\" \\ Solo",
        artist = "AC/DC\tBand",
        album = "Live \u00e9dition",
        fileName = "01 - Track.flac",
        folderPath = "/Music/ACDC",
        durationMs = 245_000L,
        bitrateKbps = 1411,
        sampleRateHz = 96_000,
        channelMode = ChannelMode.STEREO,
        bitDepth = 24,
        codecLabel = "FLAC",
      )
    val track2 =
      AudioTrack(
        id = "track-2",
        uriString = "content://media/external/audio/102",
        title = "Mono Intro",
        artist = "Artist",
        fileName = "02.mp3",
        folderPath = "/Music",
        durationMs = 90_000L,
        bitrateKbps = 192,
        sampleRateHz = 44_100,
        channelMode = ChannelMode.MONO,
      )

    store.save(
      PlaybackSessionSnapshot(
        queue = listOf(track2, track1),
        unshuffledQueue = listOf(track1, track2),
        currentIndex = 1,
        positionMs = 123_456L,
        savedAtEpochMs = 1_700_000_000_000L,
      ),
    )

    val loaded = store.load()
    assertNotNull(loaded)
    assertEquals(listOf(track2, track1), loaded!!.queue)
    assertEquals(listOf(track1, track2), loaded.unshuffledQueue)
    assertEquals(1, loaded.currentIndex)
    assertEquals(123_456L, loaded.positionMs)
    assertEquals(1_700_000_000_000L, loaded.savedAtEpochMs)
  }

  @Test
  fun savingEmptyQueueDeletesPersistedSession() = runTest {
    val gateway = InMemoryByteStoreGateway()
    val store = PlaybackSessionStore(gateway, UnconfinedTestDispatcher(testScheduler))
    val track =
      AudioTrack(
        id = "t1",
        uriString = "file:///music/1.mp3",
        title = "T1",
        artist = "A1",
        fileName = "1.mp3",
        folderPath = "/music",
        durationMs = 10_000L,
      )
    store.save(PlaybackSessionSnapshot(listOf(track), listOf(track), 0, 5_000L, 100L))
    assertNotNull(store.load())

    store.save(PlaybackSessionSnapshot(emptyList(), emptyList(), -1, 0L, 200L))
    assertNull(store.load())
  }

  @Test
  fun corruptOrInvalidSchemaJsonReturnsNullSafely() = runTest {
    val gateway = InMemoryByteStoreGateway()
    val store = PlaybackSessionStore(gateway, UnconfinedTestDispatcher(testScheduler))
    gateway.writeBytes(PlaybackSessionStore.SESSION_FILE_NAME, "{not-valid-json".toByteArray())
    assertNull(store.load())

    gateway.writeBytes(
      PlaybackSessionStore.SESSION_FILE_NAME,
      "{\"version\":99,\"queue\":[]}".toByteArray(),
    )
    assertNull(store.load())
  }

  @Test
  fun updatePositionAndIndexIfMatchingPreservesUnshuffledOrder() = runTest {
    val gateway = InMemoryByteStoreGateway()
    val store = PlaybackSessionStore(gateway, UnconfinedTestDispatcher(testScheduler))
    val track1 = AudioTrack("t1", "u1", "One", "A", fileName = "1.mp3", folderPath = "/m", durationMs = 60_000L)
    val track2 = AudioTrack("t2", "u2", "Two", "A", fileName = "2.mp3", folderPath = "/m", durationMs = 60_000L)
    store.save(
      PlaybackSessionSnapshot(
        queue = listOf(track2, track1),
        unshuffledQueue = listOf(track1, track2),
        currentIndex = 0,
        positionMs = 1_000L,
        savedAtEpochMs = 100L,
      ),
    )

    store.updatePositionAndIndexIfMatching(
      trackId = "t1",
      currentIndex = 1,
      positionMs = 42_000L,
      savedAtEpochMs = 500L,
    )

    val updated = store.load()!!
    assertEquals(1, updated.currentIndex)
    assertEquals(42_000L, updated.positionMs)
    assertEquals(listOf(track1, track2), updated.unshuffledQueue)
  }

  @Test
  fun forDirectorySharesSingletonPerCanonicalPathAndIsolatesDistinctDirs() {
    val dirA = tempFolder.newFolder("session_a")
    val dirB = tempFolder.newFolder("session_b")
    val aliasA = File(dirA, ".")

    val storeA1 = PlaybackSessionStore.forDirectory(dirA)
    val storeA2 = PlaybackSessionStore.forDirectory(aliasA)
    val storeB = PlaybackSessionStore.forDirectory(dirB)

    assertSame(storeA1, storeA2)
    assertNotSame(storeA1, storeB)
  }
}
