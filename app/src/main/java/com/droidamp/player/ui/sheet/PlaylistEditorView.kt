package com.droidamp.player.ui.sheet

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import kotlin.math.abs
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.PlaylistSortOrder
import com.droidamp.player.domain.model.formatWinampDuration
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.storage.QueueTapAction
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.ChassisTitleBar
import com.droidamp.player.ui.components.DroidAmpMotion
import com.droidamp.player.ui.components.HardwarePanel
import com.droidamp.player.ui.components.HardwareText
import com.droidamp.player.ui.components.LocalMotionLab
import com.droidamp.player.ui.components.MicroMenuAction
import com.droidamp.player.ui.components.RecessedWell
import com.droidamp.player.ui.components.RetroMicroMenuPopup
import com.droidamp.player.ui.components.rememberDroidAmpHaptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class PlaylistMicroMenu {
  NONE,
  REM,
  MISC,
  LIST,
}

internal data class PlaylistDisplayEntry(
  val originalIndex: Int,
  val track: AudioTrack,
  val rowKey: String,
)

internal fun buildPlaylistDisplayEntries(
  queue: List<AudioTrack>,
  jumpFilterQuery: String,
): List<PlaylistDisplayEntry> {
  val seenCounts = HashMap<String, Int>(queue.size)
  val allEntries =
    queue.mapIndexed { idx, track ->
      val occurrence = seenCounts.getOrDefault(track.id, 0)
      seenCounts[track.id] = occurrence + 1
      PlaylistDisplayEntry(
        originalIndex = idx,
        track = track,
        rowKey = "${track.id}#$occurrence",
      )
    }
  if (jumpFilterQuery.isBlank()) return allEntries
  return allEntries.filter { entry ->
    entry.track.displayLabel.contains(jumpFilterQuery, ignoreCase = true) ||
      entry.track.fileName.contains(jumpFilterQuery, ignoreCase = true)
  }
}

internal fun stepEphemeralDisplayEntries(
  entries: List<PlaylistDisplayEntry>,
  movingOriginalIndices: Set<Int>,
  stepDir: Int,
): List<PlaylistDisplayEntry>? =
  if (movingOriginalIndices.isEmpty()) {
    null
  } else {
    stepEphemeralDisplayEntriesWhere(entries, stepDir) { it.originalIndex in movingOriginalIndices }
  }

internal fun stepEphemeralDisplayEntriesByKey(
  entries: List<PlaylistDisplayEntry>,
  movingRowKeys: Set<String>,
  stepDir: Int,
): List<PlaylistDisplayEntry>? =
  if (movingRowKeys.isEmpty()) {
    null
  } else {
    stepEphemeralDisplayEntriesWhere(entries, stepDir) { it.rowKey in movingRowKeys }
  }

internal fun computePostDropSettlingRowKeys(
  entries: List<PlaylistDisplayEntry>,
  movingRowKeys: Set<String>,
): Set<String> {
  if (entries.isEmpty() || movingRowKeys.isEmpty()) return emptySet()
  val seenCounts = HashMap<String, Int>(entries.size)
  val settlingKeys = HashSet<String>(movingRowKeys.size)
  for (entry in entries) {
    val trackId = entry.track.id
    val occurrence = seenCounts[trackId] ?: 0
    seenCounts[trackId] = occurrence + 1
    if (entry.rowKey in movingRowKeys) {
      settlingKeys.add("$trackId#$occurrence")
    }
  }
  return settlingKeys
}

private inline fun stepEphemeralDisplayEntriesWhere(
  entries: List<PlaylistDisplayEntry>,
  stepDir: Int,
  predicate: (PlaylistDisplayEntry) -> Boolean,
): List<PlaylistDisplayEntry>? {
  if (entries.isEmpty() || stepDir == 0) return null
  val positions = ArrayList<Int>(4)
  for (i in entries.indices) {
    if (predicate(entries[i])) {
      positions.add(i)
    }
  }
  if (positions.isEmpty()) return null
  val mutable = entries.toMutableList()
  if (stepDir < 0) {
    if (positions.first() <= 0) return null
    for (pos in positions) {
      val tmp = mutable[pos - 1]
      mutable[pos - 1] = mutable[pos]
      mutable[pos] = tmp
    }
  } else {
    if (positions.last() >= mutable.lastIndex) return null
    for (pos in positions.asReversed()) {
      val tmp = mutable[pos + 1]
      mutable[pos + 1] = mutable[pos]
      mutable[pos] = tmp
    }
  }
  return mutable
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlaylistEditorView(
  queue: List<AudioTrack>,
  currentIndex: Int,
  selectedIndices: Set<Int>,
  showJumpFilter: Boolean,
  jumpFilterQuery: String,
  activeMicroMenu: PlaylistMicroMenu,
  showClearQueueConfirm: Boolean,
  onTrackClick: (Int) -> Unit,
  onTrackDoubleClick: (Int) -> Unit,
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
  modifier: Modifier = Modifier,
  showBottomActionBar: Boolean = true,
  bottomActionBarProgressProvider: () -> Float = { if (showBottomActionBar) 1f else 0f },
  queueTapAction: QueueTapAction = QueueTapAction.DOUBLE_TAP,
  hapticFeedbackEnabled: Boolean = true,
  isShuffleEnabled: Boolean = false,
  shuffleScrollEpoch: Int = 0,
  onMoveTrack: (fromIndex: Int, toIndex: Int) -> Unit = { _, _ -> },
  onMoveTracksStep: (anchorIndex: Int, delta: Int) -> Boolean = { _, _ -> false },
) {
  val skin = LocalDroidAmpSkin.current
  val density = LocalDensity.current
  val motionLab = LocalMotionLab.current
  val droidHaptics = rememberDroidAmpHaptics(hapticFeedbackEnabled && motionLab.hapticFeedbackEnabled)
  val scope = rememberCoroutineScope()
  val useQueueMotion = motionLab.queueReorderEnabled
  val rowHeightDp = 42.dp
  val rowHeightPx = with(density) { rowHeightDp.toPx() }
  val indexColWidth =
    when {
      queue.size >= 1000 -> 44.dp
      queue.size >= 100 -> 36.dp
      else -> 28.dp
    }
  val canDragReorder = jumpFilterQuery.isBlank()
  val filteredEntries =
    remember(queue, jumpFilterQuery) {
      buildPlaylistDisplayEntries(queue = queue, jumpFilterQuery = jumpFilterQuery)
    }
  val minSelectedIndex = remember(selectedIndices) { selectedIndices.minOrNull() }
  val maxSelectedIndex = remember(selectedIndices) { selectedIndices.maxOrNull() }
  val listState = rememberLazyListState()
  val jumpFocusRequester = remember { FocusRequester() }
  val keyboardController = LocalSoftwareKeyboardController.current

  var ephemeralEntries by remember { mutableStateOf<List<PlaylistDisplayEntry>?>(null) }
  var draggedRowKey by remember { mutableStateOf<String?>(null) }
  var dragOffsetY by remember { mutableFloatStateOf(0f) }
  var dragStartPosIndex by remember { mutableIntStateOf(-1) }
  var dragCurrentPosIndex by remember { mutableIntStateOf(-1) }
  var dragAnchorOriginalIndex by remember { mutableIntStateOf(-1) }
  var dragMovingOriginals by remember { mutableStateOf<Set<Int>>(emptySet()) }
  var dragMovingRowKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
  var settlingPreCommitRowKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
  var settlingPostCommitRowKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
  var committedTrackIdOrder by remember { mutableStateOf<List<String>?>(null) }
  var dragViewportY by remember { mutableFloatStateOf(Float.NaN) }
  var wellCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
  var wellViewportHeightPx by remember { mutableFloatStateOf(0f) }
  val settleOffsetAnim = remember { Animatable(0f) }
  var lastHandledShuffleEpoch by rememberSaveable { mutableIntStateOf(shuffleScrollEpoch) }
  var randomizeScrollEpoch by remember { mutableIntStateOf(0) }

  val committedMatchesFiltered =
    committedTrackIdOrder != null &&
      filteredEntries.size == committedTrackIdOrder!!.size &&
      filteredEntries.indices.all { i -> filteredEntries[i].track.id == committedTrackIdOrder!![i] }
  val usingEphemeral =
    ephemeralEntries != null &&
      (draggedRowKey != null || (committedTrackIdOrder != null && !committedMatchesFiltered))
  val displayEntries = if (usingEphemeral) ephemeralEntries!! else filteredEntries
  val latestFilteredEntries by rememberUpdatedState(filteredEntries)
  val latestDisplayEntries by rememberUpdatedState(displayEntries)
  val latestSelectedIndices by rememberUpdatedState(selectedIndices)
  val latestQueueSize by rememberUpdatedState(queue.size)
  val latestOnMoveTrack by rememberUpdatedState(onMoveTrack)
  val latestOnMoveTracksStep by rememberUpdatedState(onMoveTracksStep)
  val latestOnTrackClick by rememberUpdatedState(onTrackClick)
  val latestUseQueueMotion by rememberUpdatedState(useQueueMotion)

  val activeDraggingKeys: Set<String> =
    if (draggedRowKey != null) dragMovingRowKeys else emptySet()
  val activeSettlingKeys: Set<String> =
    if (usingEphemeral) settlingPreCommitRowKeys else settlingPostCommitRowKeys

  LaunchedEffect(filteredEntries, committedMatchesFiltered) {
    if (draggedRowKey == null && ephemeralEntries != null &&
      (committedTrackIdOrder == null || committedMatchesFiltered)
    ) {
      ephemeralEntries = null
      committedTrackIdOrder = null
    }
  }

  LaunchedEffect(committedTrackIdOrder) {
    if (committedTrackIdOrder != null) {
      delay(250L)
      if (draggedRowKey == null) {
        ephemeralEntries = null
        committedTrackIdOrder = null
      }
    }
  }

  val beginEphemeralDrag: (entry: PlaylistDisplayEntry, initialOffsetY: Float) -> Unit = { entry, initialOffsetY ->
    val baseList = latestFilteredEntries
    val startPos = baseList.indexOfFirst { it.rowKey == entry.rowKey }
    if (startPos >= 0) {
      settlingPreCommitRowKeys = emptySet()
      settlingPostCommitRowKeys = emptySet()
      scope.launch { settleOffsetAnim.snapTo(0f) }
      val anchorOrig = entry.originalIndex
      val currentSel = latestSelectedIndices
      val movingOrigSet = if (anchorOrig in currentSel) currentSel else setOf(anchorOrig)
      val movingKeySet =
        baseList.mapNotNull { item ->
          if (item.originalIndex in movingOrigSet) item.rowKey else null
        }.toSet()
      ephemeralEntries = baseList
      committedTrackIdOrder = null
      dragStartPosIndex = startPos
      dragCurrentPosIndex = startPos
      dragAnchorOriginalIndex = anchorOrig
      dragMovingOriginals = movingOrigSet
      dragMovingRowKeys = movingKeySet
      draggedRowKey = entry.rowKey
      dragOffsetY = initialOffsetY
      droidHaptics.performDetentSnap()
    }
  }

  val consumeLocalDragSteps: () -> Unit = {
    var working = ephemeralEntries ?: latestDisplayEntries
    var changed = false
    while (dragOffsetY >= rowHeightPx * 0.55f) {
      val next = stepEphemeralDisplayEntriesByKey(working, dragMovingRowKeys, stepDir = 1) ?: break
      working = next
      dragCurrentPosIndex += 1
      dragOffsetY -= rowHeightPx
      changed = true
      droidHaptics.performPotTick()
    }
    while (dragOffsetY <= -rowHeightPx * 0.55f) {
      val next = stepEphemeralDisplayEntriesByKey(working, dragMovingRowKeys, stepDir = -1) ?: break
      working = next
      dragCurrentPosIndex -= 1
      dragOffsetY += rowHeightPx
      changed = true
      droidHaptics.performPotTick()
    }
    if (changed) {
      val savedIndex = listState.firstVisibleItemIndex
      val savedOffset = listState.firstVisibleItemScrollOffset
      ephemeralEntries = working
      listState.requestScrollToItem(savedIndex, savedOffset)
    }
  }

  val finalizeDragRelease: () -> Unit = {
    if (draggedRowKey != null || ephemeralEntries != null) {
      val residual = dragOffsetY
      val netDelta = dragCurrentPosIndex - dragStartPosIndex
      val anchorOrig = dragAnchorOriginalIndex
      val movingOrigs = dragMovingOriginals
      val movingKeys = dragMovingRowKeys
      val workingSnapshot = ephemeralEntries
      draggedRowKey = null
      dragOffsetY = 0f
      dragViewportY = Float.NaN
      dragStartPosIndex = -1
      dragCurrentPosIndex = -1
      dragAnchorOriginalIndex = -1
      dragMovingOriginals = emptySet()
      dragMovingRowKeys = emptySet()

      if (netDelta != 0 && anchorOrig >= 0) {
        val savedIndex = listState.firstVisibleItemIndex
        val savedOffset = listState.firstVisibleItemScrollOffset
        if (workingSnapshot != null) {
          committedTrackIdOrder = workingSnapshot.map { it.track.id }
        }
        val handledByStep = latestOnMoveTracksStep(anchorOrig, netDelta)
        if (!handledByStep && movingOrigs.size == 1 && latestQueueSize > 0) {
          latestOnMoveTrack(anchorOrig, (anchorOrig + netDelta).coerceIn(0, latestQueueSize - 1))
        }
        listState.requestScrollToItem(savedIndex, savedOffset)
      } else {
        ephemeralEntries = null
        committedTrackIdOrder = null
      }

      if (latestUseQueueMotion && abs(residual) > 0.5f && movingKeys.isNotEmpty()) {
        settlingPreCommitRowKeys = movingKeys
        settlingPostCommitRowKeys =
          if (workingSnapshot != null && netDelta != 0) {
            computePostDropSettlingRowKeys(workingSnapshot, movingKeys)
          } else {
            movingKeys
          }
        scope.launch {
          try {
            settleOffsetAnim.snapTo(residual)
            settleOffsetAnim.animateTo(
              targetValue = 0f,
              animationSpec = spring(dampingRatio = 0.92f, stiffness = 950f),
            )
          } finally {
            settlingPreCommitRowKeys = emptySet()
            settlingPostCommitRowKeys = emptySet()
          }
        }
      } else {
        settlingPreCommitRowKeys = emptySet()
        settlingPostCommitRowKeys = emptySet()
      }
    }
  }

  LaunchedEffect(draggedRowKey) {
    if (draggedRowKey == null) return@LaunchedEffect
    val edgeZonePx = with(density) { 42.dp.toPx() }
    val maxSpeedPxPerFrame = with(density) { 14.dp.toPx() }
    while (draggedRowKey != null) {
      withFrameNanos {
        val vy = dragViewportY
        val vh = wellViewportHeightPx
        if (!vy.isNaN() && vh > 0f) {
          val deltaScroll =
            when {
              vy < edgeZonePx && listState.canScrollBackward -> {
                val ratio = ((edgeZonePx - vy) / edgeZonePx).coerceIn(0f, 1f)
                -maxSpeedPxPerFrame * ratio
              }
              vy > vh - edgeZonePx && listState.canScrollForward -> {
                val ratio = ((vy - (vh - edgeZonePx)) / edgeZonePx).coerceIn(0f, 1f)
                maxSpeedPxPerFrame * ratio
              }
              else -> 0f
            }
          if (abs(deltaScroll) > 0.25f) {
            val consumed = listState.dispatchRawDelta(deltaScroll)
            if (abs(consumed) > 0.1f) {
              dragOffsetY += consumed
              consumeLocalDragSteps()
            }
          }
        }
      }
    }
  }

  LaunchedEffect(showJumpFilter) {
    if (showJumpFilter) {
      jumpFocusRequester.requestFocus()
      keyboardController?.show()
    }
  }

  LaunchedEffect(shuffleScrollEpoch, queue, currentIndex) {
    if (shuffleScrollEpoch != lastHandledShuffleEpoch) {
      lastHandledShuffleEpoch = shuffleScrollEpoch
      if (jumpFilterQuery.isBlank() && filteredEntries.isNotEmpty()) {
        val targetIdx =
          if (isShuffleEnabled) {
            0
          } else {
            (currentIndex - 1).coerceIn(0, filteredEntries.lastIndex)
          }
        listState.scrollToItem(targetIdx)
      }
    }
  }

  LaunchedEffect(randomizeScrollEpoch, queue) {
    if (randomizeScrollEpoch > 0 && jumpFilterQuery.isBlank() && filteredEntries.isNotEmpty()) {
      listState.scrollToItem(0)
    }
  }

  Column(
    modifier = modifier.fillMaxSize(),
  ) {
    if (showJumpFilter) {
      RecessedWell(
        modifier = Modifier.fillMaxWidth().height(34.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxSize(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          HardwareText(text = "JUMP:", color = skin.vfd.phosphorDim)
          BasicTextField(
            value = jumpFilterQuery,
            onValueChange = onJumpFilterChange,
            singleLine = true,
            textStyle = skin.typography.trackRow.copy(color = skin.vfd.phosphorPrimary),
            cursorBrush = SolidColor(skin.vfd.phosphorPrimary),
            modifier = Modifier.weight(1f).focusRequester(jumpFocusRequester),
          )
          BeveledButton(
            label = "×",
            contentDescription = "Close jump filter",
            onClick = {
              keyboardController?.hide()
              onToggleJumpFilter()
            },
            modifier = Modifier.height(24.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
          )
        }
      }
      Spacer(Modifier.height(5.dp))
    }

    // Recessed pitch-black Winamp queue well (no extra LCD banner per ADR-020)
    RecessedWell(
      modifier = Modifier.weight(1f).fillMaxWidth(),
      backgroundColor = skin.playlist.normalBackground,
      contentPadding = PaddingValues(2.dp),
    ) {
      if (displayEntries.isEmpty()) {
        Box(
          modifier = Modifier.fillMaxSize().padding(top = 28.dp),
          contentAlignment = Alignment.TopCenter,
        ) {
          Text(
            text =
              if (queue.isEmpty()) {
                "QUEUE EMPTY — SWIPE OR TAP LIBRARY"
              } else {
                "NO MATCHING TRACKS"
              },
            style = skin.typography.vfdInfo,
            color = skin.vfd.phosphorDim,
          )
        }
      } else {
        LazyColumn(
          state = listState,
          userScrollEnabled = draggedRowKey == null,
          modifier =
            Modifier
              .fillMaxSize()
              .onGloballyPositioned { coords ->
                wellCoords = coords
                wellViewportHeightPx = coords.size.height.toFloat()
              }
              .pointerInput(canDragReorder) {
                if (!canDragReorder) return@pointerInput
                try {
                  detectDragGesturesAfterLongPress(
                    onDragStart = { offset ->
                      val hitItem =
                        listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                          offset.y >= item.offset && offset.y <= item.offset + item.size
                        }
                      val entry = hitItem?.let { latestDisplayEntries.getOrNull(it.index) }
                      if (entry != null) {
                        dragViewportY = offset.y
                        beginEphemeralDrag(entry, 0f)
                      }
                    },
                    onDrag = { change, dragAmount ->
                      if (draggedRowKey == null) return@detectDragGesturesAfterLongPress
                      change.consume()
                      dragOffsetY += dragAmount.y
                      dragViewportY =
                        (if (dragViewportY.isNaN()) change.position.y else dragViewportY + dragAmount.y)
                      consumeLocalDragSteps()
                    },
                    onDragEnd = { finalizeDragRelease() },
                    onDragCancel = { finalizeDragRelease() },
                  )
                } finally {
                  if (draggedRowKey != null) {
                    finalizeDragRelease()
                  }
                }
              },
        ) {
          itemsIndexed(
            items = displayEntries,
            key = { _, entry -> entry.rowKey },
            contentType = { _, _ -> "queue_row" },
          ) { displayIndex, entry ->
            val originalIndex = entry.originalIndex
            val track = entry.track
            val isCurrent = originalIndex == currentIndex
            val isSelected = originalIndex in selectedIndices
            val isAnchorDragged = draggedRowKey == entry.rowKey
            val isDragging = entry.rowKey in activeDraggingKeys
            val isSettling = entry.rowKey in activeSettlingKeys
            val latestRowEntry by rememberUpdatedState(entry)
            val rawRowBg =
              if (isSelected) skin.playlist.selectedBackground else skin.playlist.normalBackground
            val rowBg =
              if (useQueueMotion) {
                animateColorAsState(
                  targetValue = rawRowBg,
                  animationSpec = tween(durationMillis = 90),
                  label = "queueRowBg",
                ).value
              } else {
                rawRowBg
              }
            val liftProgress =
              if (useQueueMotion) {
                animateFloatAsState(
                  targetValue = if (isDragging) 1f else 0f,
                  animationSpec = spring(dampingRatio = 0.90f, stiffness = 1200f),
                  label = "queueRowLift",
                ).value
              } else {
                0f
              }
            val liftedRowBg =
              if (!isSelected && liftProgress > 0.001f) {
                lerp(rowBg, skin.chassis.panelSurface, 0.45f * liftProgress)
              } else {
                rowBg
              }
            val rowTextColor =
              when {
                isSelected -> skin.playlist.selectedText
                isCurrent -> skin.playlist.currentText
                else -> skin.playlist.normalText
              }
            val itemAnimModifier =
              if (useQueueMotion) {
                Modifier.animateItem(
                  fadeInSpec = tween(durationMillis = 120, easing = LinearOutSlowInEasing),
                  fadeOutSpec = tween(durationMillis = 100),
                  placementSpec = if (isDragging || isSettling) null else DroidAmpMotion.QueueReflowSpring,
                )
              } else {
                Modifier
              }

            // Fixed 42.dp row height prevents vertical layout shift when selecting/deselecting (ADR-023)
            Row(
              modifier =
                itemAnimModifier
                  .fillMaxWidth()
                  .height(rowHeightDp)
                  .zIndex(if (isDragging || isSettling) 2f else 0f)
                  .graphicsLayer {
                    translationY =
                      when {
                        isDragging -> dragOffsetY
                        isSettling -> settleOffsetAnim.value
                        else -> 0f
                      }
                    if (liftProgress > 0.001f) {
                      scaleX = 1f + 0.02f * liftProgress
                      scaleY = 1f + 0.028f * liftProgress
                      shadowElevation = (8.dp * liftProgress).toPx()
                    }
                  }
                  .background(liftedRowBg)
                  .combinedClickable(
                    onClick = {
                      if (queueTapAction == QueueTapAction.SINGLE_TAP) {
                        onTrackDoubleClick(originalIndex)
                      } else {
                        onTrackClick(originalIndex)
                      }
                    },
                    onDoubleClick = {
                      if (queueTapAction == QueueTapAction.DOUBLE_TAP) {
                        onTrackDoubleClick(originalIndex)
                      }
                    },
                  )
                  .padding(end = 6.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              // Generous 44dp wide × 42dp high immediate-drag left grip (120Hz ephemeral reorder + root coords)
              var gripCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
              Box(
                modifier =
                  Modifier
                    .width(44.dp)
                    .fillMaxHeight()
                    .systemGestureExclusion()
                    .onGloballyPositioned { gripCoords = it }
                    .pointerInput(entry.rowKey, canDragReorder) {
                      try {
                        awaitEachGesture {
                          val down = awaitFirstDown(requireUnconsumed = false)
                          if (!canDragReorder) {
                            down.consume()
                            while (true) {
                              val event = awaitPointerEvent()
                              val change = event.changes.firstOrNull() ?: break
                              if (!change.pressed) {
                                latestOnTrackClick(latestRowEntry.originalIndex)
                                break
                              }
                            }
                            return@awaitEachGesture
                          }

                          down.consume()
                          val c = gripCoords
                          val downRoot = c?.takeIf { it.isAttached }?.localToRoot(down.position) ?: down.position
                          var prevRootY = downRoot.y
                          var startedDrag = false
                          val dragStartSlop = viewConfiguration.touchSlop * 0.5f

                          try {
                            while (true) {
                              val event = awaitPointerEvent()
                              val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
                              if (!change.pressed) {
                                if (!startedDrag) {
                                  val gc = gripCoords
                                  val upRoot = gc?.takeIf { it.isAttached }?.localToRoot(change.position) ?: downRoot
                                  if (abs(upRoot.x - downRoot.x) < viewConfiguration.touchSlop &&
                                    abs(upRoot.y - downRoot.y) < viewConfiguration.touchSlop
                                  ) {
                                    latestOnTrackClick(latestRowEntry.originalIndex)
                                  }
                                }
                                if (draggedRowKey == entry.rowKey) {
                                  finalizeDragRelease()
                                }
                                break
                              }
                              if (!startedDrag && change.isConsumed) {
                                break
                              }
                              val gc = gripCoords
                              val curRoot = gc?.takeIf { it.isAttached }?.localToRoot(change.position) ?: change.position
                              val rootDySincePrev = curRoot.y - prevRootY
                              prevRootY = curRoot.y
                              change.consume()

                              if (!startedDrag && abs(curRoot.y - downRoot.y) >= dragStartSlop) {
                                startedDrag = true
                                val wellTopRootY = wellCoords?.takeIf { it.isAttached }?.localToRoot(Offset.Zero)?.y ?: 0f
                                dragViewportY = curRoot.y - wellTopRootY
                                beginEphemeralDrag(latestRowEntry, curRoot.y - downRoot.y)
                                consumeLocalDragSteps()
                              } else if (startedDrag) {
                                dragOffsetY += rootDySincePrev
                                val wellTopRootY = wellCoords?.takeIf { it.isAttached }?.localToRoot(Offset.Zero)?.y ?: 0f
                                dragViewportY = curRoot.y - wellTopRootY
                                consumeLocalDragSteps()
                              }
                            }
                          } finally {
                            if (startedDrag && draggedRowKey == entry.rowKey) {
                              finalizeDragRelease()
                            }
                          }
                        }
                      } finally {
                        if (draggedRowKey == entry.rowKey) {
                          finalizeDragRelease()
                        }
                      }
                    },
                contentAlignment = Alignment.Center,
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                  Text(
                    text = "≡",
                    style = skin.typography.buttonLabel,
                    color = if (isSelected || isCurrent) rowTextColor else skin.playlist.indexNumberText,
                    modifier = androidx.compose.ui.Modifier.semantics {
                      this.contentDescription = "Drag to reorder track"
                    },
                  )
                  if (isAnchorDragged && activeDraggingKeys.size > 1) {
                    Text(
                      text = "×${activeDraggingKeys.size}",
                      style = skin.typography.microLabel,
                      color = skin.vfd.phosphorBright,
                    )
                  }
                }
              }
              val displayedNum =
                if (usingEphemeral) displayIndex + 1 else originalIndex + 1
              Text(
                text = "$displayedNum.",
                style = skin.typography.trackRow,
                color = if (isSelected || isCurrent) rowTextColor else skin.playlist.indexNumberText,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.widthIn(min = indexColWidth).padding(end = 4.dp),
              )
              Text(
                text = track.displayLabel,
                style = skin.typography.trackRow,
                color = rowTextColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
              )
              Spacer(Modifier.width(6.dp))
              Text(
                text = formatWinampDuration(track.durationMs),
                style = skin.typography.trackRow,
                color = rowTextColor,
                maxLines = 1,
                softWrap = false,
              )
              val canMoveSelectionUp =
                if (minSelectedIndex != null) minSelectedIndex > 0 else originalIndex > 0
              val canMoveSelectionDown =
                if (maxSelectedIndex != null) maxSelectedIndex < queue.lastIndex else originalIndex < queue.lastIndex
              if (useQueueMotion) {
                AnimatedVisibility(
                  visible = isSelected,
                  enter =
                    expandHorizontally(
                      animationSpec =
                        spring(
                          dampingRatio = 0.95f,
                          stiffness = 1100f,
                          visibilityThreshold = IntSize.VisibilityThreshold,
                        ),
                      expandFrom = Alignment.End,
                    ) + fadeIn(tween(100)),
                  exit =
                    shrinkHorizontally(
                      animationSpec =
                        spring(
                          dampingRatio = 0.95f,
                          stiffness = 1100f,
                          visibilityThreshold = IntSize.VisibilityThreshold,
                        ),
                      shrinkTowards = Alignment.End,
                    ) + fadeOut(tween(80)),
                ) {
                  Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(6.dp))
                    BeveledButton(
                      label = "▲",
                      onClick = { onMoveTrackUp(originalIndex) },
                      enabled = canMoveSelectionUp,
                      modifier = Modifier.height(26.dp),
                      contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                      contentDescription = "Move track up",
                    )
                    Spacer(Modifier.width(2.dp))
                    BeveledButton(
                      label = "▼",
                      onClick = { onMoveTrackDown(originalIndex) },
                      enabled = canMoveSelectionDown,
                      modifier = Modifier.height(26.dp),
                      contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                      contentDescription = "Move track down",
                    )
                  }
                }
              } else if (isSelected) {
                Spacer(Modifier.width(6.dp))
                BeveledButton(
                  label = "▲",
                  onClick = { onMoveTrackUp(originalIndex) },
                  enabled = canMoveSelectionUp,
                  modifier = Modifier.height(26.dp),
                  contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                  contentDescription = "Move track up",
                )
                Spacer(Modifier.width(2.dp))
                BeveledButton(
                  label = "▼",
                  onClick = { onMoveTrackDown(originalIndex) },
                  enabled = canMoveSelectionDown,
                  modifier = Modifier.height(26.dp),
                  contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                  contentDescription = "Move track down",
                )
              }
            }
          }
        }
      }
    }

    // Focused 3-Button Winamp Context Bar (ADR-019 / ADR-020: [REM] [MISC] [LIST])
    CollapsiblePanSlot(
      isTargetExpanded = showBottomActionBar,
      progressProvider = bottomActionBarProgressProvider,
      topGap = 5.dp,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Box(modifier = Modifier.weight(1f)) {
          BeveledButton(
            label = "REM",
            onClick = { onOpenMicroMenu(PlaylistMicroMenu.REM) },
            spriteNormal = skin.sprites.mobileRemNormal,
            spritePressed = skin.sprites.mobileRemPressed,
            modifier = Modifier.fillMaxWidth().height(32.dp),
            contentPadding = PaddingValues(0.dp),
          )
          RetroMicroMenuPopup(
            expanded = activeMicroMenu == PlaylistMicroMenu.REM,
            title = "REMOVE",
            actions =
              listOf(
                MicroMenuAction("REM SELECTED", onRemoveSelected),
                MicroMenuAction("CROP SELECTED", onCropSelected),
                MicroMenuAction("CLEAR QUEUE", onRequestClearQueue),
              ),
            onDismiss = onDismissMicroMenu,
          )
        }

        Box(modifier = Modifier.weight(1f)) {
          BeveledButton(
            label = "MISC",
            onClick = { onOpenMicroMenu(PlaylistMicroMenu.MISC) },
            spriteNormal = skin.sprites.mobileMiscNormal,
            spritePressed = skin.sprites.mobileMiscPressed,
            modifier = Modifier.fillMaxWidth().height(32.dp),
            contentPadding = PaddingValues(0.dp),
          )
          RetroMicroMenuPopup(
            expanded = activeMicroMenu == PlaylistMicroMenu.MISC,
            title = "MISC OPTS",
            actions =
              listOf(
                MicroMenuAction("JUMP / FILTER", onToggleJumpFilter),
                MicroMenuAction("SORT BY TITLE") { onSortQueue(PlaylistSortOrder.TITLE) },
                MicroMenuAction("SORT BY FILE") { onSortQueue(PlaylistSortOrder.FILENAME) },
                MicroMenuAction("REVERSE QUEUE", onReverseQueue),
                MicroMenuAction("RANDOMIZE") {
                  randomizeScrollEpoch++
                  onRandomizeQueue()
                },
              ),
            onDismiss = onDismissMicroMenu,
          )
        }

        Box(modifier = Modifier.weight(1f)) {
          BeveledButton(
            label = "LIST",
            onClick = { onOpenMicroMenu(PlaylistMicroMenu.LIST) },
            spriteNormal = skin.sprites.mobileListNormal,
            spritePressed = skin.sprites.mobileListPressed,
            modifier = Modifier.fillMaxWidth().height(32.dp),
            contentPadding = PaddingValues(0.dp),
          )
          RetroMicroMenuPopup(
            expanded = activeMicroMenu == PlaylistMicroMenu.LIST,
            title = "LIST OPTS",
            actions =
              listOf(
                MicroMenuAction("NEW QUEUE", onNewQueue),
                MicroMenuAction("LOAD PLAYLIST", onLoadPlaylist),
                MicroMenuAction("SAVE AS PLAYLIST...", onSavePlaylist),
              ),
            onDismiss = onDismissMicroMenu,
          )
        }
      }
    }
  }

  if (showClearQueueConfirm) {
    Dialog(onDismissRequest = onDismissClearQueueConfirm) {
      HardwarePanel(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
          ChassisTitleBar(title = "CLEAR QUEUE")
          Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            RecessedWell(
              modifier = Modifier.fillMaxWidth(),
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
              Text(
                text = "REMOVE ALL ${queue.size} TRACKS FROM CURRENT QUEUE?",
                style = skin.typography.vfdInfo,
                color = skin.vfd.phosphorPrimary,
              )
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              BeveledButton(
                label = "CANCEL",
                onClick = onDismissClearQueueConfirm,
                modifier = Modifier.weight(1f).height(34.dp),
              )
              BeveledButton(
                label = "CLEAR",
                onClick = onConfirmClearQueue,
                highlighted = true,
                modifier = Modifier.weight(1f).height(34.dp),
              )
            }
          }
        }
      }
    }
  }
}
