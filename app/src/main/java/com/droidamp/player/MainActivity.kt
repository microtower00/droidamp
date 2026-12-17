package com.droidamp.player

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.droidamp.player.diagnostics.DroidAmpDiagnostics
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.interop.DetectedWinampFormat
import com.droidamp.player.interop.DroidAmpFileSniffer
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.storage.AppPreferences
import com.droidamp.player.storage.KeepScreenOnMode
import com.droidamp.player.storage.StorageSupportedFormats
import com.droidamp.player.ui.components.ObserveRecomposition
import com.droidamp.player.ui.rack.DroidAmpRackScreen
import com.droidamp.player.ui.rack.DroidAmpViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : ComponentActivity() {
  private val incomingViewIntents = Channel<Intent>(Channel.UNLIMITED)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    DroidAmpDiagnostics.install(applicationContext)

    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
    )

    if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW && intent.data != null) {
      incomingViewIntents.trySend(intent)
    }

    val appContainer = DroidAmpAppContainer.getInstance(applicationContext)
    val skinRepo = appContainer.skinRepository
    val bootStartMs = SystemClock.uptimeMillis()
    val decorView = window.decorView
    decorView.viewTreeObserver.addOnPreDrawListener(
      object : ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
          val ready =
            skinRepo.isInitialSkinHydrated.value ||
              (SystemClock.uptimeMillis() - bootStartMs) >= MAX_SKIN_HYDRATE_WAIT_MS
          if (ready) {
            if (decorView.viewTreeObserver.isAlive) {
              decorView.viewTreeObserver.removeOnPreDrawListener(this)
            }
            return true
          }
          decorView.postInvalidateOnAnimation()
          return false
        }
      },
    )

    setContent {
      val activeSkin by skinRepo.activeSkin.collectAsStateWithLifecycle()
      CompositionLocalProvider(LocalDroidAmpSkin provides activeSkin) {
        val rackViewModel: DroidAmpViewModel = viewModel(factory = appContainer.viewModelFactory())
        val notificationPermissionLauncher =
          rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
              appContainer.audioEngine.refreshMediaNotification()
            }
          }
        var hasRequestedNotifPermission by rememberSaveable { mutableStateOf(false) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          val isPlaying by
            remember(rackViewModel.playbackState) {
              rackViewModel.playbackState
                .map { it.status == PlaybackStatus.PLAYING }
                .distinctUntilChanged()
            }.collectAsStateWithLifecycle(initialValue = false)
          LaunchedEffect(isPlaying) {
            if (isPlaying && !hasRequestedNotifPermission) {
              hasRequestedNotifPermission = true
              val granted =
                ContextCompat.checkSelfPermission(
                  this@MainActivity,
                  Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
              if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
              }
            }
          }
        }

        LaunchedEffect(rackViewModel) {
          for (extIntent in incomingViewIntents) {
            try {
              handleExternalViewIntent(
                intent = extIntent,
                appContainer = appContainer,
                viewModel = rackViewModel,
              )
            } catch (ce: CancellationException) {
              throw ce
            } catch (t: Throwable) {
              DroidAmpDiagnostics.recordBreadcrumb(
                "INTENT",
                "Open With failed: ${t.javaClass.simpleName}: ${t.message.orEmpty()}",
              )
              rackViewModel.showDiagnosticStatusBanner("UNABLE TO OPEN FILE")
            }
          }
        }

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

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
      incomingViewIntents.trySend(intent)
    }
  }

  private suspend fun handleExternalViewIntent(
    intent: Intent,
    appContainer: DroidAmpAppContainer,
    viewModel: DroidAmpViewModel,
  ) {
    val uri = intent.data ?: return
    val mimeType =
      withContext(Dispatchers.IO) {
        runCatching { contentResolver.getType(uri) }.getOrNull() ?: intent.type
      }?.trim()?.lowercase(Locale.ROOT)
    val fileName = resolveOpenableDisplayName(uri)
    val ext = StorageSupportedFormats.fileExtensionLower(fileName)

    val isExplicitImportOrPlaylistExt = ext in IMPORT_OR_PLAYLIST_EXTENSIONS
    val isExplicitPlaylistMime =
      mimeType != null && (mimeType.contains("mpegurl") || mimeType.contains("scpls") || mimeType.contains("pls+xml"))
    val isExplicitAudioMime =
      !isExplicitPlaylistMime &&
        !isExplicitImportOrPlaylistExt &&
        (mimeType?.startsWith("audio/") == true ||
          mimeType in EXTRA_AUDIO_MIME_TYPES ||
          StorageSupportedFormats.isAudioFile(fileName, mimeType))

    if (isExplicitAudioMime) {
      val track =
        appContainer.metadataExtractor.extractTrack(
          id = "external:$uri",
          uriString = uri.toString(),
          fileName = fileName,
          folderPath = "External",
        )
      viewModel.openExternalAudioTrack(track)
      return
    }

    val rawBytes = readUriBytesBounded(uri)
    if (rawBytes == null) {
      viewModel.showDiagnosticStatusBanner("UNABLE TO READ ${fileName.uppercase()}")
      return
    }

    if (isExplicitImportOrPlaylistExt || isExplicitPlaylistMime) {
      viewModel.handleIncomingFile(
        fileName = fileName,
        rawBytes = rawBytes,
        uriString = uri.toString(),
      )
      return
    }

    val sniffed = DroidAmpFileSniffer.sniff(rawBytes, fileName)
    if (sniffed !is DetectedWinampFormat.Unsupported) {
      viewModel.handleIncomingFile(
        fileName = fileName,
        rawBytes = rawBytes,
        uriString = uri.toString(),
      )
      return
    }

    val probedTrack =
      appContainer.metadataExtractor.extractTrack(
        id = "external:$uri",
        uriString = uri.toString(),
        fileName = fileName,
        folderPath = "External",
      )
    if (probedTrack.durationMs > 0L || probedTrack.codecLabel.isNotEmpty()) {
      viewModel.openExternalAudioTrack(probedTrack)
    } else {
      viewModel.showDiagnosticStatusBanner("UNSUPPORTED FILE: ${fileName.uppercase()}")
    }
  }

  private suspend fun resolveOpenableDisplayName(uri: Uri): String =
    withContext(Dispatchers.IO) {
      val queried =
        runCatching {
          var display: String? = null
          contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
              if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) display = cursor.getString(idx)
              }
            }
          display?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
      queried ?: uri.lastPathSegment?.substringAfterLast('/')?.trim()?.ifEmpty { null } ?: "audio_file"
    }

  private suspend fun readUriBytesBounded(uri: Uri): ByteArray? =
    withContext(Dispatchers.IO) {
      runCatching {
        contentResolver.openInputStream(uri)?.use { input ->
          val buffer = ByteArray(16 * 1024)
          val out = java.io.ByteArrayOutputStream()
          var total = 0
          while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAX_EXTERNAL_IMPORT_BYTES) return@runCatching null
            out.write(buffer, 0, read)
          }
          out.toByteArray()
        }
      }.getOrNull()
    }

  private companion object {
    const val MAX_SKIN_HYDRATE_WAIT_MS = 240L
    const val MAX_EXTERNAL_IMPORT_BYTES = 32 * 1024 * 1024
    val IMPORT_OR_PLAYLIST_EXTENSIONS = setOf("wsz", "eqf", "m3u", "m3u8", "pls", "q1", "q2", "ini")
    val EXTRA_AUDIO_MIME_TYPES = setOf("application/ogg", "application/flac", "application/x-flac")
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
  val appPreferencesState = appPreferencesFlow.collectAsStateWithLifecycle()
  val playbackStateState = playbackStateFlow.collectAsStateWithLifecycle()

  val shouldKeepScreenOn by
    remember(appPreferencesState, playbackStateState) {
      derivedStateOf {
        when (appPreferencesState.value.keepScreenOnMode) {
          KeepScreenOnMode.OFF -> false
          KeepScreenOnMode.WHILE_PLAYING ->
            playbackStateState.value.status == PlaybackStatus.PLAYING
          KeepScreenOnMode.ALWAYS -> true
        }
      }
    }

  LaunchedEffect(shouldKeepScreenOn) {
    onKeepScreenOnChanged(shouldKeepScreenOn)
  }

  content()
}
