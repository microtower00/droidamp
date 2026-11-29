package com.droidamp.player.ui.sheet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.domain.model.formatWinampDuration
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.skin.TransportIconType
import com.droidamp.player.ui.components.BeveledIconButton
import com.droidamp.player.ui.components.RecessedWell

/**
 * Compact Winamp bottom transport micro-bar (`|< ▶ ❚❚ ■ >|` + elapsed/total time).
 * Duplicate `⏏` Eject button intentionally omitted per ADR-010.
 */
@Composable
fun PlaylistMicroTransportBar(
  playbackState: PlaybackState,
  onPrev: () -> Unit,
  onPlay: () -> Unit,
  onPause: () -> Unit,
  onStop: () -> Unit,
  onNext: () -> Unit,
  modifier: Modifier = Modifier,
  positionMsProvider: () -> Long = { playbackState.positionMs },
) {
  val skin = LocalDroidAmpSkin.current

  Row(
    modifier = modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    BeveledIconButton(
      icon = TransportIconType.PREV,
      contentDescription = "Previous track",
      onClick = onPrev,
      glyphSize = 12.dp,
      enablePressHaptic = true,
      modifier = Modifier.weight(1f).height(28.dp),
    )
    BeveledIconButton(
      icon = TransportIconType.PLAY,
      contentDescription = "Play",
      onClick = onPlay,
      highlighted = playbackState.status == PlaybackStatus.PLAYING,
      glyphSize = 12.dp,
      enablePressHaptic = true,
      modifier = Modifier.weight(1f).height(28.dp),
    )
    BeveledIconButton(
      icon = TransportIconType.PAUSE,
      contentDescription = "Pause",
      onClick = onPause,
      highlighted = playbackState.status == PlaybackStatus.PAUSED,
      glyphSize = 12.dp,
      enablePressHaptic = true,
      modifier = Modifier.weight(1f).height(28.dp),
    )
    BeveledIconButton(
      icon = TransportIconType.STOP,
      contentDescription = "Stop",
      onClick = onStop,
      glyphSize = 12.dp,
      enablePressHaptic = true,
      modifier = Modifier.weight(1f).height(28.dp),
    )
    BeveledIconButton(
      icon = TransportIconType.NEXT,
      contentDescription = "Next track",
      onClick = onNext,
      glyphSize = 12.dp,
      enablePressHaptic = true,
      modifier = Modifier.weight(1f).height(28.dp),
    )

    RecessedWell(
      modifier = Modifier.height(28.dp),
      contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    ) {
      MicroTransportClockText(
        positionMsProvider = positionMsProvider,
        totalDurationMs = playbackState.totalQueueDurationMs,
        modifier = Modifier.align(Alignment.Center),
      )
    }
  }
}

@Composable
private fun MicroTransportClockText(
  positionMsProvider: () -> Long,
  totalDurationMs: Long,
  modifier: Modifier = Modifier,
) {
  val skin = LocalDroidAmpSkin.current
  val positionSec by remember(positionMsProvider) {
    derivedStateOf { (positionMsProvider() / 1000L).coerceAtLeast(0L) }
  }
  val currentTime = remember(positionSec) { formatWinampDuration(positionSec * 1000L) }
  val totalTime = remember(totalDurationMs) { formatWinampDuration(totalDurationMs) }
  Text(
    text = "$currentTime/$totalTime",
    style = skin.typography.vfdInfo,
    color = skin.vfd.phosphorPrimary,
    maxLines = 1,
    modifier = modifier,
  )
}
