package com.droidamp.player.ui.sheet

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.FolderContents
import com.droidamp.player.domain.model.FolderEntry
import com.droidamp.player.domain.model.LibraryViewLevel
import com.droidamp.player.domain.model.SavedPlaylistEntry
import com.droidamp.player.domain.model.formatWinampDuration
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.DroidAmpMotion
import com.droidamp.player.ui.components.LocalMotionLab
import com.droidamp.player.ui.components.RecessedWell
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private data class LibraryNavSnapshot(
  val level: LibraryViewLevel,
  val depth: Int,
  val folderContents: FolderContents,
)

/**
 * iPod-style Library browser (`ROOT` -> `FOLDERS` | `PLAYLISTS`) enforcing ADR-009 & ADR-020:
 * - Top-level root presents `FOLDERS` and `PLAYLISTS` cleanly with zero double tab-bar clutter.
 * - Folder row: single-tap explores; inline `[▶]` replace-plays & switches to QUEUE; `[+]` enqueues & stays.
 * - Track row: single-tap selects (never destructive); double-tap or `[▶]` strict Winamp single-track replace-play;
 *   `[+]` enqueues & stays in LIBRARY with haptic tick, `[Q×N]` row badge, and transient breadcrumb confirmation.
 * - Bottom contextual action bar (`[▶ PLAY (N)]`, `[+ QUEUE (N)]`, `[✕]`) appears ONLY when 1+ items are selected.
 */
@Composable
fun LibraryBrowserView(
  hasLinkedRoots: Boolean,
  libraryViewLevel: LibraryViewLevel,
  folderContents: FolderContents,
  playlists: List<SavedPlaylistEntry>,
  selectedTrackIds: Set<String>,
  selectedPlaylistId: String?,
  queueCountByTrackId: Map<String, Int>,
  libraryFeedbackBanner: String?,
  onSelectMusicFolder: () -> Unit,
  onOpenLibraryRoot: () -> Unit,
  onOpenLibraryFolders: () -> Unit,
  onOpenLibraryPlaylists: () -> Unit,
  onNavigateUp: () -> Unit,
  onOpenFolder: (FolderEntry) -> Unit,
  onPlayFolder: (FolderEntry) -> Unit,
  onEnqueueFolder: (FolderEntry) -> Unit,
  onPlayCurrentFolder: () -> Unit,
  onEnqueueCurrentFolder: () -> Unit,
  onToggleTrackSelection: (AudioTrack) -> Unit,
  onPlayTrack: (AudioTrack) -> Unit,
  onEnqueueTrack: (AudioTrack) -> Unit,
  onSelectPlaylist: (SavedPlaylistEntry) -> Unit,
  onPlayPlaylist: (SavedPlaylistEntry) -> Unit,
  onEnqueuePlaylist: (SavedPlaylistEntry) -> Unit,
  onPlayPrimarySelection: () -> Unit,
  onEnqueuePrimarySelection: () -> Unit,
  onClearSelection: () -> Unit,
  modifier: Modifier = Modifier,
  hapticFeedbackEnabled: Boolean = true,
) {
  val skin = LocalDroidAmpSkin.current
  val haptics = LocalHapticFeedback.current
  val motionLab = LocalMotionLab.current

  val hasSelection =
    when (libraryViewLevel) {
      LibraryViewLevel.FOLDERS -> selectedTrackIds.isNotEmpty()
      LibraryViewLevel.PLAYLISTS -> selectedPlaylistId != null
      LibraryViewLevel.ROOT, LibraryViewLevel.SKINS -> false
    }

  Column(
    modifier = modifier.fillMaxSize(),
    verticalArrangement = Arrangement.spacedBy(5.dp),
  ) {
    if (!hasLinkedRoots && libraryViewLevel != LibraryViewLevel.ROOT) {
      EmptyFolderWell(
        onSelectMusicFolder = onSelectMusicFolder,
        modifier = Modifier.weight(1f).fillMaxWidth(),
      )
    } else {
      // Breadcrumb bar (doubles as transient 2s enqueue confirmation well with zero layout jump)
      val breadcrumbText =
        libraryFeedbackBanner
          ?: when (libraryViewLevel) {
            LibraryViewLevel.ROOT, LibraryViewLevel.SKINS -> "LIBRARY"
            LibraryViewLevel.PLAYLISTS -> "LIBRARY / PLAYLISTS"
            LibraryViewLevel.FOLDERS -> {
              if (folderContents.currentPathSegments.isEmpty()) {
                "LIBRARY / FOLDERS"
              } else {
                "LIBRARY / " + folderContents.currentPathSegments.joinToString(" / ").uppercase()
              }
            }
          }
      val isFeedback = libraryFeedbackBanner != null

      // Fixed-height breadcrumb bar (doubles as 2s enqueue confirmation well with ZERO layout shift)
      RecessedWell(
        modifier = Modifier.fillMaxWidth().height(32.dp),
        backgroundColor = if (isFeedback) skin.vfd.wellBackground else skin.playlist.breadcrumbBackground,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxSize(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text(
            text = breadcrumbText,
            style = skin.typography.microLabel,
            color = if (isFeedback) skin.vfd.phosphorBright else skin.playlist.breadcrumbText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
          // Inline whole-folder Play / Queue actions when inside a browsable folder
          if (libraryViewLevel == LibraryViewLevel.FOLDERS &&
            folderContents.currentFolderUri != null &&
            !isFeedback
          ) {
            BeveledButton(
              label = "▶ ALL",
              onClick = onPlayCurrentFolder,
              modifier = Modifier.height(24.dp),
              contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            )
            BeveledButton(
              label = "+ ALL",
              onClick = {
                if (hapticFeedbackEnabled) {
                  haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                onEnqueueCurrentFolder()
              },
              modifier = Modifier.height(24.dp),
              contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            )
          }
        }
      }

      // Main recessed browser list
      RecessedWell(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        backgroundColor = skin.playlist.normalBackground,
        contentPadding = PaddingValues(2.dp),
      ) {
        val navDepth =
          when (libraryViewLevel) {
            LibraryViewLevel.ROOT, LibraryViewLevel.SKINS -> 0
            LibraryViewLevel.PLAYLISTS -> 1
            LibraryViewLevel.FOLDERS -> 1 + folderContents.currentPathSegments.size
          }
        val currentSnapshot =
          LibraryNavSnapshot(
            level = libraryViewLevel,
            depth = navDepth,
            folderContents = folderContents,
          )

        val renderBrowserLevel: @Composable (LibraryNavSnapshot) -> Unit = { snapshot ->
          val levelFolders = snapshot.folderContents
          when (snapshot.level) {
            LibraryViewLevel.ROOT, LibraryViewLevel.SKINS -> {
              LazyColumn(modifier = Modifier.fillMaxSize()) {
                item(key = "root-folders", contentType = "root_action") {
                  Row(
                    modifier =
                      Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenLibraryFolders)
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Column(modifier = Modifier.weight(1f)) {
                      Text(
                        text = "> [DIR] FOLDERS",
                        style = skin.typography.trackRow,
                        color = skin.playlist.folderAccentText,
                      )
                      val sub =
                        if (levelFolders.currentPathSegments.isEmpty()) {
                          "BROWSE YOUR MUSIC FOLDERS"
                        } else {
                          "RESUME: ${levelFolders.currentPathSegments.joinToString(" / ").uppercase()}"
                        }
                      Text(
                        text = sub,
                        style = skin.typography.microLabel,
                        color = skin.vfd.phosphorDim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                      )
                    }
                  }
                }

                item(key = "root-playlists", contentType = "root_action") {
                  Row(
                    modifier =
                      Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenLibraryPlaylists)
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Column(modifier = Modifier.weight(1f)) {
                      Text(
                        text = "> [LST] PLAYLISTS",
                        style = skin.typography.trackRow,
                        color = skin.playlist.normalText,
                      )
                      val savedLabel = if (playlists.size == 1) "1 SAVED PLAYLIST" else "${playlists.size} SAVED PLAYLISTS"
                      Text(
                        text = savedLabel,
                        style = skin.typography.microLabel,
                        color = skin.vfd.phosphorDim,
                      )
                    }
                  }
                }
              }
            }

            LibraryViewLevel.FOLDERS -> {
              LazyColumn(modifier = Modifier.fillMaxSize()) {
                item(key = "nav-up", contentType = "nav_up") {
                  Row(
                    modifier =
                      Modifier
                        .fillMaxWidth()
                        .clickable(
                          onClick = {
                            if (levelFolders.canNavigateUp) {
                              onNavigateUp()
                            } else {
                              onOpenLibraryRoot()
                            }
                          },
                        )
                        .padding(horizontal = 8.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Text(
                      text =
                        if (levelFolders.canNavigateUp) {
                          "[..]  PARENT FOLDER"
                        } else {
                          "[..]  BACK TO LIBRARY"
                        },
                      style = skin.typography.trackRow,
                      color = skin.playlist.currentText,
                    )
                  }
                }

                // Folder rows: tap = explore; inline [▶] / [+]
                items(items = levelFolders.folders, key = { "dir-${it.uriString}" }, contentType = { "dir_row" }) { folder ->
                  Row(
                    modifier =
                      Modifier
                        .fillMaxWidth()
                        .clickable { onOpenFolder(folder) }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Text(
                      text = "[DIR] ${folder.name}",
                      style = skin.typography.trackRow,
                      color = skin.playlist.folderAccentText,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                      modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    BeveledButton(
                      label = "▶",
                      onClick = { onPlayFolder(folder) },
                      spriteNormal = skin.sprites.mobileRowPlayNormal,
                      spritePressed = skin.sprites.mobileRowPlayPressed,
                      modifier = Modifier.size(width = 32.dp, height = 28.dp),
                      contentPadding = PaddingValues(0.dp),
                      contentDescription = "Play folder ${folder.name}",
                    )
                    Spacer(Modifier.width(4.dp))
                    BeveledButton(
                      label = "+",
                      onClick = {
                        if (hapticFeedbackEnabled) {
                          haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        onEnqueueFolder(folder)
                      },
                      spriteNormal = skin.sprites.mobileRowEnqueueNormal,
                      spritePressed = skin.sprites.mobileRowEnqueuePressed,
                      modifier = Modifier.size(width = 32.dp, height = 28.dp),
                      contentPadding = PaddingValues(0.dp),
                      contentDescription = "Enqueue folder ${folder.name}",
                    )
                  }
                }

                // Track rows: 0ms instant single-tap select (double-tap dropped per ADR-024); inline [▶] plays; [+] enqueues
                items(items = levelFolders.tracks, key = { "trk-${it.id}" }, contentType = { "track_row" }) { track ->
                  val isSelected = track.id in selectedTrackIds
                  val inQueueCount = queueCountByTrackId[track.id] ?: 0
                  val rowBg =
                    if (isSelected) skin.playlist.selectedBackground else skin.playlist.normalBackground
                  val rowFg =
                    if (isSelected) skin.playlist.selectedText else skin.playlist.normalText
                  val durationFg =
                    if (isSelected) rowFg.copy(alpha = 0.85f) else skin.vfd.phosphorDim

                  Row(
                    modifier =
                      Modifier
                        .fillMaxWidth()
                        .background(rowBg)
                        .clickable { onToggleTrackSelection(track) }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    PingPongSelectableTrackTitle(
                      text = track.displayLabel,
                      isSelected = isSelected,
                      color = rowFg,
                      modifier = Modifier.weight(1f),
                    )
                    if (inQueueCount > 0) {
                      Spacer(Modifier.width(6.dp))
                      Text(
                        text = if (inQueueCount == 1) "[Q]" else "[Q×$inQueueCount]",
                        style = skin.typography.microLabel,
                        color = if (isSelected) rowFg else skin.vfd.phosphorPrimary,
                      )
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                      text = formatWinampDuration(track.durationMs),
                      style = skin.typography.microLabel,
                      color = durationFg,
                    )
                    Spacer(Modifier.width(8.dp))
                    BeveledButton(
                      label = "▶",
                      onClick = { onPlayTrack(track) },
                      spriteNormal = skin.sprites.mobileRowPlayNormal,
                      spritePressed = skin.sprites.mobileRowPlayPressed,
                      modifier = Modifier.size(width = 32.dp, height = 28.dp),
                      contentPadding = PaddingValues(0.dp),
                      contentDescription = "Play ${track.displayLabel}",
                    )
                    Spacer(Modifier.width(4.dp))
                    BeveledButton(
                      label = "+",
                      onClick = {
                        if (hapticFeedbackEnabled) {
                          haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        onEnqueueTrack(track)
                      },
                      spriteNormal = skin.sprites.mobileRowEnqueueNormal,
                      spritePressed = skin.sprites.mobileRowEnqueuePressed,
                      modifier = Modifier.size(width = 32.dp, height = 28.dp),
                      contentPadding = PaddingValues(0.dp),
                      contentDescription = "Enqueue ${track.displayLabel}",
                    )
                  }
                }

                if (levelFolders.folders.isEmpty() && levelFolders.tracks.isEmpty()) {
                  item(key = "empty-dir", contentType = "empty") {
                    Box(
                      modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                      contentAlignment = Alignment.Center,
                    ) {
                      Text(
                        text = "EMPTY FOLDER",
                        style = skin.typography.vfdInfo,
                        color = skin.vfd.phosphorDim,
                      )
                    }
                  }
                }
              }
            }

            LibraryViewLevel.PLAYLISTS -> {
              LazyColumn(modifier = Modifier.fillMaxSize()) {
                item(key = "pl-back", contentType = "nav_up") {
                  Row(
                    modifier =
                      Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenLibraryRoot)
                        .padding(horizontal = 8.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Text(
                      text = "[..]  BACK TO LIBRARY",
                      style = skin.typography.trackRow,
                      color = skin.playlist.currentText,
                    )
                  }
                }

                if (playlists.isEmpty()) {
                  item(key = "empty-playlists", contentType = "empty") {
                    Box(
                      modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                      contentAlignment = Alignment.Center,
                    ) {
                      Text(
                        text = "NO SAVED PLAYLISTS FOUND",
                        style = skin.typography.vfdInfo,
                        color = skin.vfd.phosphorDim,
                      )
                    }
                  }
                } else {
                  items(items = playlists, key = { it.id }, contentType = { "playlist_row" }) { pl ->
                    val isSelected = pl.id == selectedPlaylistId
                    val rowBg =
                      if (isSelected) skin.playlist.selectedBackground else skin.playlist.normalBackground
                    val rowFg =
                      if (isSelected) skin.playlist.selectedText else skin.playlist.normalText
                    Row(
                      modifier =
                        Modifier
                          .fillMaxWidth()
                          .background(rowBg)
                          .clickable { onSelectPlaylist(pl) }
                          .padding(horizontal = 6.dp, vertical = 7.dp),
                      verticalAlignment = Alignment.CenterVertically,
                    ) {
                      Column(modifier = Modifier.weight(1f)) {
                        Text(
                          text = "[${pl.format.uppercase()}] ${pl.name}",
                          style = skin.typography.trackRow,
                          color = rowFg,
                          maxLines = 1,
                          overflow = TextOverflow.Ellipsis,
                        )
                        val trackWord = if (pl.trackCount == 1) "TRACK" else "TRACKS"
                        Text(
                          text = "${pl.trackCount} $trackWord · ${formatWinampDuration(pl.totalDurationMs)}",
                          style = skin.typography.microLabel,
                          color = if (isSelected) rowFg else skin.vfd.phosphorDim,
                        )
                      }
                      Spacer(Modifier.width(6.dp))
                      BeveledButton(
                        label = "▶",
                        onClick = { onPlayPlaylist(pl) },
                        spriteNormal = skin.sprites.mobileRowPlayNormal,
                        spritePressed = skin.sprites.mobileRowPlayPressed,
                        modifier = Modifier.size(width = 32.dp, height = 28.dp),
                        contentPadding = PaddingValues(0.dp),
                        contentDescription = "Play playlist ${pl.name}",
                      )
                      Spacer(Modifier.width(4.dp))
                      BeveledButton(
                        label = "+",
                        onClick = {
                          if (hapticFeedbackEnabled) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                          }
                          onEnqueuePlaylist(pl)
                        },
                        spriteNormal = skin.sprites.mobileRowEnqueueNormal,
                        spritePressed = skin.sprites.mobileRowEnqueuePressed,
                        modifier = Modifier.size(width = 32.dp, height = 28.dp),
                        contentPadding = PaddingValues(0.dp),
                        contentDescription = "Enqueue playlist ${pl.name}",
                      )
                    }
                  }
                }
              }
            }
          }
        }

        if (motionLab.spatialNavEnabled) {
          AnimatedContent(
            targetState = currentSnapshot,
            contentKey = { Triple(it.level, it.depth, it.folderContents.currentFolderUri) },
            label = "libraryDepthSlide",
            transitionSpec = {
              val drillingDeeper = targetState.depth >= initialState.depth
              if (drillingDeeper) {
                (
                  slideInHorizontally(
                    tween(durationMillis = 180, easing = DroidAmpMotion.MechanicalShutterEasing),
                  ) { it / 3 } + fadeIn(tween(120))
                ) togetherWith (
                  slideOutHorizontally(tween(durationMillis = 160)) { -it / 4 } + fadeOut(tween(100))
                )
              } else {
                (
                  slideInHorizontally(
                    tween(durationMillis = 180, easing = DroidAmpMotion.MechanicalShutterEasing),
                  ) { -it / 3 } + fadeIn(tween(120))
                ) togetherWith (
                  slideOutHorizontally(tween(durationMillis = 160)) { it / 4 } + fadeOut(tween(100))
                )
              }
            },
          ) { snapshot ->
            renderBrowserLevel(snapshot)
          }
        } else {
          renderBrowserLevel(currentSnapshot)
        }
      }

      // Contextual Selection Bar: ONLY visible when 1+ items are selected (ADR-020)
      val renderSelectionBar: @Composable () -> Unit = {
        val countSuffix =
          if (libraryViewLevel == LibraryViewLevel.FOLDERS && selectedTrackIds.isNotEmpty()) {
            " (${selectedTrackIds.size})"
          } else {
            ""
          }
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          BeveledButton(
            label = "▶ PLAY$countSuffix",
            onClick = onPlayPrimarySelection,
            highlighted = true,
            modifier = Modifier.weight(1.2f).height(32.dp),
            contentPadding = PaddingValues(0.dp),
          )
          BeveledButton(
            label = "+ QUEUE$countSuffix",
            onClick = {
              if (hapticFeedbackEnabled) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              }
              onEnqueuePrimarySelection()
            },
            modifier = Modifier.weight(1.2f).height(32.dp),
            contentPadding = PaddingValues(0.dp),
          )
          BeveledButton(
            label = "✕",
            contentDescription = "Clear selection",
            onClick = onClearSelection,
            modifier = Modifier.width(38.dp).height(32.dp),
            contentPadding = PaddingValues(0.dp),
          )
        }
      }

      when {
        motionLab.reducedMotion -> {
          AnimatedVisibility(
            visible = hasSelection,
            enter = EnterTransition.None,
            exit = ExitTransition.None,
          ) {
            renderSelectionBar()
          }
        }

        motionLab.spatialNavEnabled -> {
          AnimatedVisibility(
            visible = hasSelection,
            enter =
              expandVertically(
                animationSpec =
                  spring(
                    dampingRatio = 0.95f,
                    stiffness = 1200f,
                    visibilityThreshold = IntSize.VisibilityThreshold,
                  ),
              ) + fadeIn(tween(100)),
            exit =
              shrinkVertically(
                animationSpec =
                  spring(
                    dampingRatio = 0.95f,
                    stiffness = 1200f,
                    visibilityThreshold = IntSize.VisibilityThreshold,
                  ),
              ) + fadeOut(tween(80)),
          ) {
            renderSelectionBar()
          }
        }

        hasSelection -> renderSelectionBar()
      }
    }
  }
}

/**
 * Displays a track title with crisp ellipsis when unselected, and smoothly cycles forward &
 * backward (ping-pong marquee) when selected so long titles/filenames are readable in full (ADR-024).
 */
@Composable
private fun PingPongSelectableTrackTitle(
  text: String,
  isSelected: Boolean,
  color: Color,
  modifier: Modifier = Modifier,
) {
  val skin = LocalDroidAmpSkin.current
  val reducedMotion = LocalMotionLab.current.reducedMotion
  if (!isSelected || reducedMotion) {
    Text(
      text = text,
      style = skin.typography.trackRow,
      color = color,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = modifier,
    )
    return
  }

  val scrollState = rememberScrollState()
  LaunchedEffect(text, isSelected) {
    scrollState.scrollTo(0)
    delay(350L)
    while (true) {
      val max =
        scrollState.maxValue.takeIf { it > 0 }
          ?: snapshotFlow { scrollState.maxValue }.first { it > 0 }
      val durationMs = (max * 14).coerceIn(1_200, 6_500)
      scrollState.animateScrollTo(max, tween(durationMillis = durationMs, easing = LinearEasing))
      delay(550L)
      scrollState.animateScrollTo(0, tween(durationMillis = durationMs, easing = LinearEasing))
      delay(550L)
    }
  }

  Box(modifier = modifier.horizontalScroll(scrollState, enabled = false)) {
    Text(
      text = text,
      style = skin.typography.trackRow,
      color = color,
      maxLines = 1,
      softWrap = false,
    )
  }
}
