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

  @Test
  fun stepEphemeralDisplayEntriesByKey_dragsFirstElementDownAndBackWithoutLoss() {
    val entries =
      (0 until 4).map { idx ->
        PlaylistDisplayEntry(
          originalIndex = idx,
          track = track(id = "t-$idx", title = "Track $idx", fileName = "$idx.mp3"),
          rowKey = "t-$idx#0",
        )
      }

    // Drag element #1 (index 0) down twice -> [t-1, t-2, t-0, t-3], then back to 0
    assertNull(stepEphemeralDisplayEntriesByKey(entries, movingRowKeys = setOf("t-0#0"), stepDir = -1))
    val step1 = stepEphemeralDisplayEntriesByKey(entries, movingRowKeys = setOf("t-0#0"), stepDir = 1)!!
    assertEquals(listOf("t-1#0", "t-0#0", "t-2#0", "t-3#0"), step1.map { it.rowKey })
    val step2 = stepEphemeralDisplayEntriesByKey(step1, movingRowKeys = setOf("t-0#0"), stepDir = 1)!!
    assertEquals(listOf("t-1#0", "t-2#0", "t-0#0", "t-3#0"), step2.map { it.rowKey })
    val back1 = stepEphemeralDisplayEntriesByKey(step2, movingRowKeys = setOf("t-0#0"), stepDir = -1)!!
    val back0 = stepEphemeralDisplayEntriesByKey(back1, movingRowKeys = setOf("t-0#0"), stepDir = -1)!!
    assertEquals(entries, back0)
  }

  @Test
  fun computePostDropSettlingRowKeys_targetsOnlyMovedRowAndNeverInitialSlotOccupant() {
    // Case 1: Unique tracks — drag t-0 (initial slot 0) to index 2 -> t-1 now sits at slot 0.
    // Settling set must target "t-0#0" ONLY, never "t-1#0".
    val droppedUnique =
      listOf(1, 2, 0, 3).map { orig ->
        PlaylistDisplayEntry(
          originalIndex = orig,
          track = track(id = "t-$orig", title = "Track $orig", fileName = "$orig.mp3"),
          rowKey = "t-$orig#0",
        )
      }
    assertEquals(
      setOf("t-0#0"),
      computePostDropSettlingRowKeys(droppedUnique, movingRowKeys = setOf("t-0#0")),
    )

    // Case 2: Duplicate track IDs — drag first dup ("dup#0") down past second dup ("dup#1").
    // Post-commit rebuild assigns "dup#0" to the upper dup and "dup#1" to the moved row at index 2.
    val dupTrack = track(id = "dup", title = "Dup", fileName = "dup.mp3")
    val trackB = track(id = "b", title = "B", fileName = "b.mp3")
    val trackC = track(id = "c", title = "C", fileName = "c.mp3")
    val droppedDuplicate =
      listOf(
        PlaylistDisplayEntry(originalIndex = 1, track = trackB, rowKey = "b#0"),
        PlaylistDisplayEntry(originalIndex = 2, track = dupTrack, rowKey = "dup#1"),
        PlaylistDisplayEntry(originalIndex = 0, track = dupTrack, rowKey = "dup#0"),
        PlaylistDisplayEntry(originalIndex = 3, track = trackC, rowKey = "c#0"),
      )
    assertEquals(
      setOf("dup#1"),
      computePostDropSettlingRowKeys(droppedDuplicate, movingRowKeys = setOf("dup#0")),
    )
  }
}
