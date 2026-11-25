package com.droidamp.player

import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.skin.ClassicDroidAmpSkin
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.storage.AppPreferences
import com.droidamp.player.storage.KeepScreenOnMode
import com.droidamp.player.ui.components.ObserveRecomposition
import com.droidamp.player.ui.rack.DroidAmpRackScreen
import com.droidamp.player.ui.rack.DroidAmpViewModel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
    )

    val appContainer = DroidAmpAppContainer.getInstance(applicationContext)

    setContent {
      CompositionLocalProvider(LocalDroidAmpSkin provides ClassicDroidAmpSkin) {
        val rackViewModel: DroidAmpViewModel = viewModel(factory = appContainer.viewModelFactory())
        KeepScreenOnRoot(
          appPreferencesFlow = rackViewModel.appPreferences,
          playbackStateFlow = rackViewModel.playbackState,
          onKeepScreenOnChanged = { shouldKeepScreenOn ->
            if (shouldKeepScreenOn) {
              window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
              window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
          },
        ) {
          DroidAmpRackScreen(viewModel = rackViewModel)
        }
      }
    }
  }
}

@Composable
internal fun KeepScreenOnRoot(
  appPreferencesFlow: StateFlow<AppPreferences>,
  playbackStateFlow: StateFlow<PlaybackState>,
  onKeepScreenOnChanged: (Boolean) -> Unit,
  content: @Composable () -> Unit,
) {
  ObserveRecomposition("main_root")
  val keepScreenOnMode by
    remember(appPreferencesFlow) {
      appPreferencesFlow.map { it.keepScreenOnMode }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = appPreferencesFlow.value.keepScreenOnMode)
  val isPlaying by
    remember(playbackStateFlow) {
      playbackStateFlow.map { it.status == PlaybackStatus.PLAYING }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = playbackStateFlow.value.status == PlaybackStatus.PLAYING)

  val shouldKeepScreenOn =
    when (keepScreenOnMode) {
      KeepScreenOnMode.OFF -> false
      KeepScreenOnMode.WHILE_PLAYING -> isPlaying
      KeepScreenOnMode.ALWAYS -> true
    }

  LaunchedEffect(shouldKeepScreenOn) {
    onKeepScreenOnChanged(shouldKeepScreenOn)
  }

  content()
}
