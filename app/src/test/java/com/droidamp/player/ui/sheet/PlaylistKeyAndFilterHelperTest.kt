package com.droidamp.player.ui.sheet

import com.droidamp.player.domain.model.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaylistKeyAndFilterHelperTest {

  private fun track(id: String, title: String, fileName: String) =
    AudioTrack(
      id = id,
      uriString = "content://tree/$fileName",
      title = title,
      artist = "Artist",
      album = "Album",
      fileName = fileName,
      folderPath = "Music",
      durationMs = 180_000L,
    )

  @Test
  fun stablePlaylistRowKeys_areUniqueWhenSameTrackAppearsMultipleTimes() {
    val trackA = track(id = "dup-1", title = "One More Time", fileName = "01_one_more_time.mp3")
    val trackB = track(id = "uniq-2", title = "Aerodynamic", fileName = "02_aerodynamic.mp3")

    val entries = buildPlaylistDisplayEntries(listOf(trackA, trackB, trackA), jumpFilterQuery = "")

    assertEquals(3, entries.size)
    assertEquals(listOf(0, 1, 2), entries.map { it.originalIndex })
    assertEquals(3, entries.map { it.rowKey }.toSet().size)
    assertEquals(listOf("dup-1#0", "uniq-2#0", "dup-1#1"), entries.map { it.rowKey })
  }

  @Test
  fun stablePlaylistRowKeys_preserveOriginalIndicesAcrossJumpFilter() {
    val trackA = track(id = "trk-1", title = "One More Time", fileName = "01_one_more_time.mp3")
    val trackB = track(id = "trk-2", title = "Digital Love", fileName = "02_digital_love.mp3")
    val trackC = track(id = "trk-1", title = "One More Time", fileName = "01_one_more_time.mp3")

    val filtered = buildPlaylistDisplayEntries(listOf(trackA, trackB, trackC), jumpFilterQuery = "digital")

    assertEquals(1, filtered.size)
    assertEquals(1, filtered.first().originalIndex)
    assertEquals("trk-2#0", filtered.first().rowKey)
  }

  @Test
  fun stepEphemeralDisplayEntries_reordersSingleAndMultiSelectionCleanlyAndRespectsBounds() {
    val entries =
      (0 until 5).map { idx ->
        PlaylistDisplayEntry(
          originalIndex = idx,
          track = track(id = "t-$idx", title = "Track $idx", fileName = "$idx.mp3"),
          rowKey = "t-$idx#0",
        )
      }

    // Single row move down & up
    val down1 = stepEphemeralDisplayEntries(entries, movingOriginalIndices = setOf(1), stepDir = 1)!!
    assertEquals(listOf(0, 2, 1, 3, 4), down1.map { it.originalIndex })
    val up1 = stepEphemeralDisplayEntries(down1, movingOriginalIndices = setOf(1), stepDir = -1)!!
    assertEquals(listOf(0, 1, 2, 3, 4), up1.map { it.originalIndex })

    // Multi-selection group {1, 3} moved down then back up 2 steps (matches Media3AudioEngineController parity)
    val groupDown = stepEphemeralDisplayEntries(entries, movingOriginalIndices = setOf(1, 3), stepDir = 1)!!
    assertEquals(listOf(0, 2, 1, 4, 3), groupDown.map { it.originalIndex })
    assertNull(stepEphemeralDisplayEntries(groupDown, movingOriginalIndices = setOf(1, 3), stepDir = 1))

    val groupUp1 = stepEphemeralDisplayEntries(groupDown, movingOriginalIndices = setOf(1, 3), stepDir = -1)!!
    val groupUp2 = stepEphemeralDisplayEntries(groupUp1, movingOriginalIndices = setOf(1, 3), stepDir = -1)!!
    assertEquals(listOf(1, 0, 3, 2, 4), groupUp2.map { it.originalIndex })
    assertNull(stepEphemeralDisplayEntries(groupUp2, movingOriginalIndices = setOf(1, 3), stepDir = -1))
  }
}
