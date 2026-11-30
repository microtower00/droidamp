package com.droidamp.player.ui.sheet

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.FolderContents
import com.droidamp.player.domain.model.FolderEntry
import com.droidamp.player.domain.model.LibraryViewLevel
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaylistSortOrder
import com.droidamp.player.domain.model.SavedPlaylistEntry
import com.droidamp.player.domain.model.SheetMode
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.storage.QueueTapAction
import com.droidamp.player.ui.components.BeveledLedToggleButton
import com.droidamp.player.ui.components.ChassisTitleBar
import com.droidamp.player.ui.components.DroidAmpMotion
import com.droidamp.player.ui.components.HardwarePanel
import com.droidamp.player.ui.components.LocalMotionLab
import com.droidamp.player.ui.components.ObserveRecomposition
import com.droidamp.player.ui.components.SettingsGearButton
import com.droidamp.player.ui.components.rememberDroidAmpHaptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

private class RootPanBridge {
  var nestedActive: Boolean = false
  var handedOffToRoot: Boolean = false
  var nestedDragAccumY: Float = 0f
}

/**
 * Unified, always-live Queue & Library deck docked below the Equalizer (ADR-023):
 * - Never unmounts between resting and expanded states, so 1:1 stereo-tower drag gestures never cancel.
 * - Both QUEUE (all tracks scrollable) and LIBRARY (live folders/playlists) are 100% interactive at all times.
 * - Dragging the titlebar pans the entire stereo stack (Deck + EQ + this panel) 1:1.
 * - Pulling down at scroll-top when expanded pans Deck + EQ smoothly back into view.
 */
@Composable
fun UnifiedQueueLibraryPanel(
  isExpanded: Boolean,
  sheetMode: SheetMode,
  hasLinkedRoots: Boolean,
  playbackState: PlaybackState,
  positionMsProvider: () -> Long = { playbackState.positionMs },
  selectedPlaylistIndices: Set<Int>,
  showJumpFilter: Boolean,
  jumpFilterQuery: String,
  activeMicroMenu: PlaylistMicroMenu,
  showClearQueueConfirm: Boolean,
  libraryViewLevel: LibraryViewLevel,
  folderContents: FolderContents,
  playlists: List<SavedPlaylistEntry>,
  selectedLibraryTrackIds: Set<String>,
  selectedPlaylistId: String?,
  libraryFeedbackBanner: String?,
  queueFeedbackPulseCount: Int,
  onToggleExpand: () -> Unit,
  onDragDelta: (Float) -> Unit,
  onDragFinished: (totalDragY: Float, velocityY: Float) -> Unit,
  canPullDownToCollapse: () -> Boolean,
  isMidPan: () -> Boolean,
  panProgressProvider: () -> Float = { if (isExpanded) 1f else 0f },
  onSelectMusicFolder: () -> Unit,
  onSwitchSheetMode: (SheetMode) -> Unit,
  onPlaylistTrackClick: (Int) -> Unit,
  onPlaylistTrackDoubleClick: (Int) -> Unit,
  onMoveTrackUp: (Int) -> Unit,
  onMoveTrackDown: (Int) -> Unit,
  onJumpFilterChange: (String) -> Unit,
  onToggleJumpFilter: () -> Unit,
  onOpenMicroMenu: (PlaylistMicroMenu) -> Unit,
  onDismissMicroMenu: () -> Unit,
  onRemoveSelected: () -> Unit,
  onCropSelected: () -> Unit,
  onRequestClearQueue: () -> Unit,
  onConfirmClearQueue: () -> Unit,
  onDismissClearQueueConfirm: () -> Unit,
  onSortQueue: (PlaylistSortOrder) -> Unit,
  onReverseQueue: () -> Unit,
  onRandomizeQueue: () -> Unit,
  onNewQueue: () -> Unit,
  onSavePlaylist: () -> Unit,
  onLoadPlaylist: () -> Unit,
  onOpenLibraryRoot: () -> Unit,
  onOpenLibraryFolders: () -> Unit,
  onOpenLibraryPlaylists: () -> Unit,
  onNavigateUp: () -> Unit,
  onOpenFolder: (FolderEntry) -> Unit,
  onPlayFolder: (FolderEntry) -> Unit,
  onEnqueueFolder: (FolderEntry) -> Unit,
  onPlayCurrentFolder: () -> Unit,
  onEnqueueCurrentFolder: () -> Unit,
  onToggleLibraryTrackSelection: (AudioTrack) -> Unit,
  onPlayLibraryTrack: (AudioTrack) -> Unit,
  onEnqueueLibraryTrack: (AudioTrack) -> Unit,
  onSelectLibraryPlaylist: (SavedPlaylistEntry) -> Unit,
  onPlayLibraryPlaylist: (SavedPlaylistEntry) -> Unit,
  onEnqueueLibraryPlaylist: (SavedPlaylistEntry) -> Unit,
  onPlayPrimaryLibrarySelection: () -> Unit,
  onEnqueuePrimaryLibrarySelection: () -> Unit,
  onClearLibrarySelection: () -> Unit,
  onPrev: () -> Unit,
  onPlay: () -> Unit,
  onPause: () -> Unit,
  onStop: () -> Unit,
  onNext: () -> Unit,
  modifier: Modifier = Modifier,
  onMoveTrack: (fromIndex: Int, toIndex: Int) -> Unit = { _, _ -> },
  onMoveTracksStep: (anchorIndex: Int, delta: Int) -> Boolean = { _, _ -> false },
  queueTapAction: QueueTapAction = QueueTapAction.DOUBLE_TAP,
  hapticFeedbackEnabled: Boolean = true,
  isSettingsOpen: Boolean = false,
  isExitingSettingsArmed: Boolean = false,
  onOpenSettings: () -> Unit = {},
  settingsContent: @Composable () -> Unit = {},
) {
  ObserveRecomposition("sheet_panel")
  val skin = LocalDroidAmpSkin.current
  val motionLab = LocalMotionLab.current
  val droidHaptics = rememberDroidAmpHaptics()
  val scope = rememberCoroutineScope()
  val settingsSlideProgress = remember { Animatable(if (isSettingsOpen) 1f else 0f) }
  var renderSettingsLayer by remember { mutableStateOf(isSettingsOpen) }

  LaunchedEffect(isSettingsOpen, motionLab.reducedMotion) {
    if (isSettingsOpen) {
      renderSettingsLayer = true
      if (motionLab.reducedMotion) {
        settingsSlideProgress.snapTo(1f)
      } else {
        settingsSlideProgress.animateTo(1f, DroidAmpMotion.SettingsOpenFloatSpec)
      }
    } else {
      if (motionLab.reducedMotion) {
        settingsSlideProgress.snapTo(0f)
      } else {
        settingsSlideProgress.animateTo(0f, DroidAmpMotion.SettingsCloseFloatSpec)
      }
      renderSettingsLayer = false
    }
  }

  var shuffleScrollEpoch by remember { mutableIntStateOf(0) }
  var lastObservedShuffle by remember { mutableStateOf(playbackState.shuffle) }
  LaunchedEffect(playbackState.shuffle) {
    if (playbackState.shuffle != lastObservedShuffle) {
      lastObservedShuffle = playbackState.shuffle
      shuffleScrollEpoch++
    }
  }

  val pagerState =
    rememberPagerState(
      initialPage = if (sheetMode == SheetMode.PLAYLIST) 0 else 1,
      pageCount = { 2 },
    )
  val activePagerTab by remember(pagerState) {
    derivedStateOf {
      val continuousPage = pagerState.currentPage + pagerState.currentPageOffsetFraction
      if (pagerState.settledPage == 0) {
        if (continuousPage >= 0.22f) 1 else 0
      } else {
        if (continuousPage <= 0.78f) 0 else 1
      }
    }
  }

  LaunchedEffect(sheetMode) {
    val targetPage = if (sheetMode == SheetMode.PLAYLIST) 0 else 1
    if (pagerState.currentPage != targetPage) {
      if (isSettingsOpen || renderSettingsLayer) {
        pagerState.scrollToPage(targetPage)
      } else {
        pagerState.animateScrollToPage(targetPage)
      }
    }
  }

  LaunchedEffect(pagerState.settledPage) {
    when (pagerState.settledPage) {
      0 -> if (sheetMode != SheetMode.PLAYLIST) onSwitchSheetMode(SheetMode.PLAYLIST)
      1 -> if (sheetMode != SheetMode.LIBRARY) onSwitchSheetMode(SheetMode.LIBRARY)
    }
  }

  var queueTabFlashing by remember { mutableStateOf(false) }
  LaunchedEffect(queueFeedbackPulseCount) {
    if (queueFeedbackPulseCount > 0) {
      queueTabFlashing = true
      delay(850L)
      queueTabFlashing = false
    }
  }

  val queueCountByTrackId =
    remember(playbackState.queue) {
      buildMap<String, Int> {
        playbackState.queue.forEach { track ->
          this[track.id] = (this[track.id] ?: 0) + 1
        }
      }
    }

  val latestOnDragDelta by rememberUpdatedState(onDragDelta)
  val latestOnDragFinished by rememberUpdatedState(onDragFinished)
  val latestCanPullDownToCollapse by rememberUpdatedState(canPullDownToCollapse)
  val latestIsMidPan by rememberUpdatedState(isMidPan)
  val latestIsExpanded by rememberUpdatedState(isExpanded)
  val latestIsSettingsActive by rememberUpdatedState(isSettingsOpen || renderSettingsLayer)

  // Effortless expand-on-drag-up + pull-down at scroll-top + stationary root-space handoff
  val panBridge = remember { RootPanBridge() }
  var panelCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
  val pullDownNestedScroll =
    remember {
      object : NestedScrollConnection {
        override fun onPreScroll(
          available: Offset,
          source: NestedScrollSource,
        ): Offset {
          if (latestIsSettingsActive) return Offset.Zero
          if (panBridge.handedOffToRoot) return Offset.Zero
          if (source == NestedScrollSource.UserInput && available.y != 0f) {
            if (latestIsMidPan() || (!latestIsExpanded && available.y < 0f)) {
              panBridge.nestedActive = true
              panBridge.nestedDragAccumY += available.y
              latestOnDragDelta(available.y)
              return Offset(0f, available.y)
            }
          }
          return Offset.Zero
        }

        override fun onPostScroll(
          consumed: Offset,
          available: Offset,
          source: NestedScrollSource,
        ): Offset {
          if (latestIsSettingsActive) return Offset.Zero
          if (panBridge.handedOffToRoot) return Offset.Zero
          if (source == NestedScrollSource.UserInput) {
            if ((available.y > 0f && latestCanPullDownToCollapse()) ||
              (available.y < 0f && !latestIsExpanded)
            ) {
              panBridge.nestedActive = true
              panBridge.nestedDragAccumY += available.y
              latestOnDragDelta(available.y)
              return Offset(0f, available.y)
            }
          }
          return Offset.Zero
        }

        override suspend fun onPostFling(
          consumed: Velocity,
          available: Velocity,
        ): Velocity {
          if (panBridge.nestedActive && !panBridge.handedOffToRoot) {
            val total = panBridge.nestedDragAccumY
            panBridge.nestedDragAccumY = 0f
            panBridge.nestedActive = false
            latestOnDragFinished(total, available.y)
          }
          return Velocity.Zero
        }
      }
    }

  HardwarePanel(
    modifier =
      modifier
        .fillMaxSize()
        .onGloballyPositioned { panelCoords = it }
        .pointerInput(Unit) {
          awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            panBridge.nestedActive = false
            panBridge.handedOffToRoot = false
            panBridge.nestedDragAccumY = 0f
            val c = panelCoords
            val downRoot = c?.takeIf { it.isAttached }?.localToRoot(down.position) ?: down.position
            var prevRootY = downRoot.y
            val velocityTracker = VelocityTracker()
            velocityTracker.addPosition(down.uptimeMillis, Offset.Zero)

            while (true) {
              val event = awaitPointerEvent(pass = PointerEventPass.Initial)
              val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
              val curCoords = panelCoords
              val curRoot =
                curCoords?.takeIf { it.isAttached }?.localToRoot(change.position) ?: change.position

              if (!change.pressed) {
                if (panBridge.handedOffToRoot || panBridge.nestedActive) {
                  if (panBridge.handedOffToRoot) {
                    change.consume()
                  }
                  val total = panBridge.nestedDragAccumY
                  panBridge.handedOffToRoot = false
                  panBridge.nestedActive = false
                  panBridge.nestedDragAccumY = 0f
                  latestOnDragFinished(total, velocityTracker.calculateVelocity().y)
                }
                break
              }

              val stepDy = curRoot.y - prevRootY
              prevRootY = curRoot.y
              velocityTracker.addPosition(change.uptimeMillis, Offset(0f, curRoot.y - downRoot.y))

              if (panBridge.nestedActive && !panBridge.handedOffToRoot) {
                panBridge.handedOffToRoot = true
                panBridge.nestedActive = false
              }
              if (panBridge.handedOffToRoot) {
                panBridge.nestedDragAccumY += stepDy
                change.consume()
                latestOnDragDelta(stepDy)
              }
            }
          }
        }
        .nestedScroll(pullDownNestedScroll),
  ) {
    Column(modifier = Modifier.fillMaxSize()) {
      // Draggable & tappable stereo-tower handle titlebar (never unmounted during drag!)
      val arrow = if (isExpanded) "▼" else "▲"
      val title =
        when {
          isSettingsOpen && isExitingSettingsArmed -> "RELEASE TO EXIT SETTINGS $arrow"
          isSettingsOpen -> "DROIDAMP SETTINGS $arrow"
          activePagerTab == 0 -> "DROIDAMP QUEUE (${playbackState.queue.size}) $arrow"
          else -> "DROIDAMP LIBRARY $arrow"
        }
      val drawerHeaderSprite =
        if (isExpanded) {
          skin.sprites.drawerHeaderExpandedSprite
        } else {
          skin.sprites.drawerHeaderCollapsedSprite
        }
      ChassisTitleBar(
        title = title,
        showDragGrip = true,
        customSprite = drawerHeaderSprite.takeIf { skin.sprites.hasCompletePanelHeaders },
        modifier =
          Modifier
            .stereoTowerRootVerticalDrag(
              pass = PointerEventPass.Initial,
              onDragDelta = latestOnDragDelta,
              onDragFinished = latestOnDragFinished,
            )
            .clickable {
              droidHaptics.performSwitchClick()
              onToggleExpand()
            },
      )

      Column(
        modifier =
          Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(
              start = skin.metrics.panelPadding,
              end = skin.metrics.panelPadding,
              top = skin.metrics.panelPadding,
            ),
      ) {
        Box(
          modifier =
            Modifier
              .weight(1f)
              .fillMaxWidth()
              .clipToBounds()
              .stereoTowerRootVerticalDrag(
                enabled = !isSettingsOpen && !renderSettingsLayer,
                pass = PointerEventPass.Main,
                onDragDelta = latestOnDragDelta,
                onDragFinished = latestOnDragFinished,
              ),
        ) {
          // Always-live, always-scrollable HorizontalPager: Page 0 = QUEUE, Page 1 = LIBRARY
          HorizontalPager(
            state = pagerState,
            userScrollEnabled = !isSettingsOpen && !renderSettingsLayer,
            flingBehavior = PagerDefaults.flingBehavior(state = pagerState, snapPositionalThreshold = 0.22f),
            modifier =
              Modifier
                .fillMaxSize()
                .graphicsLayer {
                  val p = settingsSlideProgress.value
                  translationX = if (p > 0.0001f) -size.width * p else 0f
                }
                .then(if (isSettingsOpen) Modifier.semantics { hideFromAccessibility() } else Modifier),
          ) { page ->
            when (page) {
              0 -> {
                if (!hasLinkedRoots && playbackState.queue.isEmpty()) {
                  EmptyFolderWell(
                    onSelectMusicFolder = onSelectMusicFolder,
                    compactPeek = !isExpanded,
                  )
                } else {
                  PlaylistEditorView(
                    queue = playbackState.queue,
                    currentIndex = playbackState.currentIndex,
                    selectedIndices = selectedPlaylistIndices,
                    showJumpFilter = showJumpFilter,
                    jumpFilterQuery = jumpFilterQuery,
                    activeMicroMenu = activeMicroMenu,
                    showClearQueueConfirm = showClearQueueConfirm,
                    showBottomActionBar = isExpanded,
                    bottomActionBarProgressProvider = panProgressProvider,
                    onTrackClick = onPlaylistTrackClick,
                    onTrackDoubleClick = onPlaylistTrackDoubleClick,
                    onMoveTrackUp = onMoveTrackUp,
                    onMoveTrackDown = onMoveTrackDown,
                    onJumpFilterChange = onJumpFilterChange,
                    onToggleJumpFilter = onToggleJumpFilter,
                    onOpenMicroMenu = onOpenMicroMenu,
                    onDismissMicroMenu = onDismissMicroMenu,
                    onRemoveSelected = onRemoveSelected,
                    onCropSelected = onCropSelected,
                    onRequestClearQueue = onRequestClearQueue,
                    onConfirmClearQueue = onConfirmClearQueue,
                    onDismissClearQueueConfirm = onDismissClearQueueConfirm,
                    onSortQueue = onSortQueue,
                    onReverseQueue = onReverseQueue,
                    onRandomizeQueue = onRandomizeQueue,
                    onNewQueue = onNewQueue,
                    onSavePlaylist = onSavePlaylist,
                    onLoadPlaylist = onLoadPlaylist,
                    queueTapAction = queueTapAction,
                    hapticFeedbackEnabled = hapticFeedbackEnabled,
                    isShuffleEnabled = playbackState.shuffle,
                    shuffleScrollEpoch = shuffleScrollEpoch,
                    onMoveTrack = onMoveTrack,
                    onMoveTracksStep = onMoveTracksStep,
                  )
                }
              }

              else -> {
                LibraryBrowserView(
                  hasLinkedRoots = hasLinkedRoots,
                  libraryViewLevel = libraryViewLevel,
                  folderContents = folderContents,
                  playlists = playlists,
                  selectedTrackIds = selectedLibraryTrackIds,
                  selectedPlaylistId = selectedPlaylistId,
                  queueCountByTrackId = queueCountByTrackId,
                  libraryFeedbackBanner = libraryFeedbackBanner,
                  onSelectMusicFolder = onSelectMusicFolder,
                  onOpenLibraryRoot = onOpenLibraryRoot,
                  onOpenLibraryFolders = onOpenLibraryFolders,
                  onOpenLibraryPlaylists = onOpenLibraryPlaylists,
                  onNavigateUp = onNavigateUp,
                  onOpenFolder = onOpenFolder,
                  onPlayFolder = onPlayFolder,
                  onEnqueueFolder = onEnqueueFolder,
                  onPlayCurrentFolder = onPlayCurrentFolder,
                  onEnqueueCurrentFolder = onEnqueueCurrentFolder,
                  onToggleTrackSelection = onToggleLibraryTrackSelection,
                  onPlayTrack = onPlayLibraryTrack,
                  onEnqueueTrack = onEnqueueLibraryTrack,
                  onSelectPlaylist = onSelectLibraryPlaylist,
                  onPlayPlaylist = onPlayLibraryPlaylist,
                  onEnqueuePlaylist = onEnqueueLibraryPlaylist,
                  onPlayPrimarySelection = onPlayPrimaryLibrarySelection,
                  onEnqueuePrimarySelection = onEnqueuePrimaryLibrarySelection,
                  onClearSelection = onClearLibrarySelection,
                  hapticFeedbackEnabled = hapticFeedbackEnabled,
                )
              }
            }
          }

          if (renderSettingsLayer) {
            Box(
              modifier =
                Modifier
                  .fillMaxSize()
                  .graphicsLayer {
                    translationX = size.width * (1f - settingsSlideProgress.value)
                  }
                  .background(skin.chassis.panelSurface),
            ) {
              settingsContent()
            }
          }
        // Close Box(weight(1f)) inside panel body Column
        }
      }

      // Bottom Thumb-Zone Primary Tabs + Micro-Transport Bar + Lip: draggable 1:1 to pan stereo tower
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .stereoTowerRootVerticalDrag(
              pass = PointerEventPass.Initial,
              onDragDelta = latestOnDragDelta,
              onDragFinished = latestOnDragFinished,
            ),
      ) {
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(
                start = skin.metrics.panelPadding,
                end = skin.metrics.panelPadding,
                bottom = skin.metrics.panelPadding,
              ),
        ) {
          Spacer(Modifier.height(5.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            val queueLabel =
              if (queueTabFlashing) {
                "QUEUE (${playbackState.queue.size}) +"
              } else {
                "QUEUE (${playbackState.queue.size})"
              }
            BeveledLedToggleButton(
              label = queueLabel,
              checked = (!isSettingsOpen && activePagerTab == 0) || queueTabFlashing,
              onClick = {
                val wasInSettings = isSettingsOpen || renderSettingsLayer
                onSwitchSheetMode(SheetMode.PLAYLIST)
                scope.launch {
                  if (wasInSettings) pagerState.scrollToPage(0) else pagerState.animateScrollToPage(0)
                }
              },
              spriteOff = skin.sprites.mobileTabQueueOff,
              spriteOn = skin.sprites.mobileTabQueueOn,
              enablePressHaptic = true,
              modifier = Modifier.weight(1f).height(30.dp),
            )
            BeveledLedToggleButton(
              label = "LIBRARY",
              checked = !isSettingsOpen && activePagerTab == 1,
              onClick = {
                val wasInSettings = isSettingsOpen || renderSettingsLayer
                onSwitchSheetMode(SheetMode.LIBRARY)
                scope.launch {
                  if (wasInSettings) pagerState.scrollToPage(1) else pagerState.animateScrollToPage(1)
                }
              },
              spriteOff = skin.sprites.mobileTabLibraryOff,
              spriteOn = skin.sprites.mobileTabLibraryOn,
              enablePressHaptic = true,
              modifier = Modifier.weight(1f).height(30.dp),
            )
            SettingsGearButton(
              onClick = onOpenSettings,
              highlighted = isSettingsOpen,
              glyphSize = 14.dp,
              enablePressHaptic = true,
              modifier = Modifier.size(30.dp),
            )
          }

          // Compact Micro-Transport Bar: smoothly couples height (including top 5.dp gap) to pan progress
          CollapsiblePanSlot(
            isTargetExpanded = isExpanded,
            progressProvider = panProgressProvider,
            topGap = 5.dp,
          ) {
            PlaylistMicroTransportBar(
              playbackState = playbackState,
              positionMsProvider = positionMsProvider,
              onPrev = onPrev,
              onPlay = onPlay,
              onPause = onPause,
              onStop = onStop,
              onNext = onNext,
            )
          }
        }

        // Mandatory safe clearance above Android's navigation gesture bar + non-interactive chassis lip
        Spacer(
          modifier =
            Modifier
              .fillMaxWidth()
              .background(skin.chassis.bottomLip)
              .navigationBarsPadding()
              .height(skin.metrics.chassisBottomLipHeight),
        )
      }
    }
  }
}

@Composable
internal fun CollapsiblePanSlot(
  isTargetExpanded: Boolean,
  progressProvider: () -> Float,
  modifier: Modifier = Modifier,
  topGap: Dp = 5.dp,
  content: @Composable () -> Unit,
) {
  val isVisible by remember(progressProvider) {
    derivedStateOf { progressProvider() > 0.001f }
  }
  if (!isTargetExpanded && !isVisible) return

  Box(
    modifier =
      modifier
        .fillMaxWidth()
        .clipToBounds()
        .graphicsLayer {
          val p = progressProvider().coerceIn(0f, 1f)
          alpha = ((p - 0.12f) / 0.88f).coerceIn(0f, 1f)
        }
        .layout { measurable, constraints ->
          val p = progressProvider().coerceIn(0f, 1f)
          val gapPx = topGap.roundToPx()
          val placeable = measurable.measure(constraints.copy(minHeight = 0))
          val fullH = placeable.height + gapPx
          val currentH = (fullH * p).roundToInt().coerceAtLeast(0)
          layout(placeable.width, currentH) {
            if (currentH > 0) {
              placeable.placeRelative(0, currentH - placeable.height)
            }
          }
        },
  ) {
    content()
  }
}

private fun Modifier.stereoTowerRootVerticalDrag(
  enabled: Boolean = true,
  pass: PointerEventPass = PointerEventPass.Main,
  onDragDelta: (Float) -> Unit,
  onDragFinished: (totalDragY: Float, velocityY: Float) -> Unit,
): Modifier =
  composed {
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnDragDelta by rememberUpdatedState(onDragDelta)
    val latestOnDragFinished by rememberUpdatedState(onDragFinished)
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    this
      .onGloballyPositioned { coords = it }
      .pointerInput(pass) {
        awaitEachGesture {
          val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
          if (!latestEnabled || (pass == PointerEventPass.Main && down.isConsumed)) {
            return@awaitEachGesture
          }
          val c = coords
          val downRoot = c?.takeIf { it.isAttached }?.localToRoot(down.position) ?: down.position
          var prevRootY = downRoot.y
          var totalDragY = 0f
          var isDragging = false
          val slopPx = viewConfiguration.touchSlop
          val velocityTracker = VelocityTracker()
          velocityTracker.addPosition(down.uptimeMillis, Offset.Zero)

          while (true) {
            val event = awaitPointerEvent(pass = pass)
            if (!latestEnabled) {
              if (isDragging) {
                latestOnDragFinished(totalDragY, velocityTracker.calculateVelocity().y)
              }
              break
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
            if (change.isConsumed) {
              if (isDragging) {
                latestOnDragFinished(totalDragY, velocityTracker.calculateVelocity().y)
              }
              break
            }
            if (!change.pressed) {
              if (isDragging) {
                change.consume()
                latestOnDragFinished(totalDragY, velocityTracker.calculateVelocity().y)
              }
              break
            }
            val curCoords = coords
            val curRoot =
              curCoords?.takeIf { it.isAttached }?.localToRoot(change.position) ?: change.position
            val totalDx = curRoot.x - downRoot.x
            val totalDy = curRoot.y - downRoot.y
            if (!isDragging) {
              if (pass == PointerEventPass.Initial && abs(totalDx) > slopPx && abs(totalDx) > abs(totalDy)) {
                break
              }
              if (abs(totalDy) >= slopPx && abs(totalDy) > abs(totalDx) * 1.2f) {
                isDragging = true
                prevRootY = curRoot.y
                velocityTracker.addPosition(change.uptimeMillis, Offset(0f, totalDy))
                change.consume()
                val overSlopDy = totalDy - sign(totalDy) * slopPx
                if (abs(overSlopDy) > 0.1f) {
                  totalDragY += overSlopDy
                  latestOnDragDelta(overSlopDy)
                }
              }
            } else {
              val stepDy = curRoot.y - prevRootY
              prevRootY = curRoot.y
              totalDragY += stepDy
              velocityTracker.addPosition(change.uptimeMillis, Offset(0f, totalDy))
              change.consume()
              latestOnDragDelta(stepDy)
            }
          }
        }
      }
  }
