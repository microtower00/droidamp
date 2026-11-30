package com.droidamp.player.ui.rack

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags
import com.droidamp.player.diagnostics.DiagnosticRuntimeSummary
import com.droidamp.player.domain.contract.PlaybackRecoveryNotice
import com.droidamp.player.ui.deck.SignalPathInspectorPopup
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.domain.model.StorageBackend
import com.droidamp.player.skin.ClassicDroidAmpSkin
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.skin.TransportIconType
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.DroidAmpMotion
import com.droidamp.player.ui.components.HardwarePanel
import com.droidamp.player.ui.components.LocalMotionLab
import com.droidamp.player.ui.components.MotionLabRuntime
import com.droidamp.player.ui.components.ObserveRecomposition
import com.droidamp.player.ui.components.RecessedWell
import com.droidamp.player.ui.components.rememberDroidAmpHaptics
import com.droidamp.player.ui.components.rememberReducedMotionEnabled
import com.droidamp.player.ui.deck.DeckGestureVisualState
import com.droidamp.player.ui.deck.MainDeckPanel
import com.droidamp.player.ui.deck.deckTwoFingerGestures
import com.droidamp.player.ui.eq.EqualizerPanel
import com.droidamp.player.ui.settings.SettingsHostScreen
import com.droidamp.player.ui.sheet.SavePlaylistDialog
import com.droidamp.player.ui.sheet.UnifiedQueueLibraryPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val FILE_NAME_SANITIZE_REGEX = Regex("[^A-Za-z0-9._-]")

@Composable
fun DroidAmpRackScreen(
  modifier: Modifier = Modifier,
  previewHolder: PreviewDroidAmpViewModel = viewModel(),
) {
  DroidAmpRackScreen(
    viewModel = previewHolder.delegate,
    modifier = modifier,
  )
}

@Composable
fun DroidAmpRackScreen(
  viewModel: DroidAmpViewModel,
  modifier: Modifier = Modifier,
  onRequestSafFolderPicker: (() -> Unit)? = null,
) {
  ObserveRecomposition("rack_screen")
  val context = LocalContext.current
  val density = LocalDensity.current
  val hasActivityResultOwner = LocalActivityResultRegistryOwner.current != null
  val scope = rememberCoroutineScope()
  val playbackStateState = viewModel.playbackState.collectAsStateWithLifecycle()
  val structuralPlaybackState by
    remember(playbackStateState) {
      derivedStateOf { playbackStateState.value.copy(positionMs = 0L) }
    }
  val visualizerFrameState = viewModel.visualizerFrame.collectAsStateWithLifecycle()
  val linkedRoots by viewModel.linkedRoots.collectAsStateWithLifecycle()
  val managedSafFolders by viewModel.managedSafFolders.collectAsStateWithLifecycle()
  val libraryScanState by viewModel.libraryScanState.collectAsStateWithLifecycle()
  val storageBackend by viewModel.storageBackend.collectAsStateWithLifecycle()
  val appPreferences by viewModel.appPreferences.collectAsStateWithLifecycle()
  val dspSettings by viewModel.dspSettings.collectAsStateWithLifecycle()
  val availableSkins by viewModel.availableSkins.collectAsStateWithLifecycle()
  val activeSkin by viewModel.activeSkin.collectAsStateWithLifecycle()
  val skinSettings by viewModel.skinSettings.collectAsStateWithLifecycle()
  val skinRecoveryNotice by viewModel.skinRecoveryNotice.collectAsStateWithLifecycle()
  val playbackRecoveryNotice by viewModel.playbackRecoveryNotice.collectAsStateWithLifecycle()
  val userEqPresets by viewModel.userEqPresets.collectAsStateWithLifecycle()
  val userAutoEqRules by viewModel.userAutoEqRules.collectAsStateWithLifecycle()
  val peqProfiles by viewModel.peqProfiles.collectAsStateWithLifecycle()
  val parametricEqState by viewModel.parametricEqState.collectAsStateWithLifecycle()
  val deviceAudioBindings by viewModel.deviceAudioBindings.collectAsStateWithLifecycle()
  val activeOutputDevice by viewModel.activeOutputDevice.collectAsStateWithLifecycle()
  val usbDacRouteStatus by viewModel.usbDacRouteStatus.collectAsStateWithLifecycle()
  val loudnessScanProgress by viewModel.loudnessScanProgress.collectAsStateWithLifecycle()
  val signalPathSnapshot by viewModel.signalPathSnapshot.collectAsStateWithLifecycle()
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()

  val lifecycleOwner = LocalLifecycleOwner.current
  var isAppForeground by remember(lifecycleOwner) {
    mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
  }
  DisposableEffect(lifecycleOwner) {
    val observer =
      LifecycleEventObserver { _, _ ->
        isAppForeground = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
      }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }
  LaunchedEffect(isAppForeground, uiState.isSheetExpanded, uiState.isSettingsOpen) {
    viewModel.setUiVisibility(
      isAppForeground = isAppForeground,
      isDeckVisible = !uiState.isSheetExpanded && !uiState.isSettingsOpen,
    )
  }
  val sheetPlaybackState = structuralPlaybackState

  var showSignalPathInspector by remember { mutableStateOf(false) }

  var pendingM3u8Export by remember { mutableStateOf<Pair<String, String>?>(null) }
  var pendingBinaryExport by remember { mutableStateOf<Pair<String, ByteArray>?>(null) }
  var pendingImportSlot by remember { mutableStateOf(ImportSlot.SKIN_WSZ) }
  var pendingRegrantFolderUri by remember { mutableStateOf<String?>(null) }

  val importSkinLauncher =
    if (hasActivityResultOwner) {
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
          viewModel.importSkinFromUri(uri.toString())
        }
      }
    } else {
      null
    }

  val importDocLauncher =
    if (hasActivityResultOwner) {
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val targetSlot = pendingImportSlot
        if (uri != null) {
          scope.launch(Dispatchers.IO) {
            val bytes =
              runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
              }.getOrNull()
            val resolvedName =
              runCatching {
                var display: String? = null
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                  ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                      val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                      if (idx >= 0) display = cursor.getString(idx)
                    }
                  }
                display?.takeIf { it.isNotBlank() }
              }.getOrNull()
                ?: uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "imported_file" }
                ?: "imported_file"
            withContext(Dispatchers.Main) {
              if (bytes != null) {
                viewModel.importFileForSlot(
                  slot = targetSlot,
                  fileName = resolvedName,
                  rawBytes = bytes,
                  uriString = uri.toString(),
                )
              }
            }
          }
        }
      }
    } else {
      null
    }

  val exportBinaryDocLauncher =
    if (hasActivityResultOwner) {
      rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val pending = pendingBinaryExport
        pendingBinaryExport = null
        if (uri != null && pending != null) {
          val (_, bytes) = pending
          scope.launch(Dispatchers.IO) {
            runCatching {
              context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
              }
            }
          }
        }
      }
    } else {
      null
    }

  val safPickerLauncher =
    if (hasActivityResultOwner) {
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val regrantTarget = pendingRegrantFolderUri
        pendingRegrantFolderUri = null
        if (uri != null) {
          val rwFlags =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
          val tookRw =
            runCatching {
              context.contentResolver.takePersistableUriPermission(uri, rwFlags)
            }.isSuccess
          if (!tookRw) {
            runCatching {
              context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
              )
            }
          }
          if (regrantTarget != null) {
            viewModel.regrantSafRoot(regrantTarget, uri.toString())
          } else {
            viewModel.onSelectMusicFolder(uri.toString())
          }
        }
      }
    } else {
      null
    }

  val mediaStorePermissionLauncher =
    if (hasActivityResultOwner) {
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.onStoragePermissionResult(granted)
      }
    } else {
      null
    }

  val createM3u8Launcher =
    if (hasActivityResultOwner) {
      rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        val pending = pendingM3u8Export
        pendingM3u8Export = null
        if (uri == null || pending == null) {
          viewModel.onM3u8FallbackExportResult(
            success = false,
            displayLabel = pending?.first ?: DroidAmpViewModel.DEFAULT_SAVED_PLAYLIST_NAME,
          )
          return@rememberLauncherForActivityResult
        }
        val (fileName, content) = pending
        scope.launch(Dispatchers.IO) {
          val success =
            runCatching {
              context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
              } ?: error("Unable to open output stream")
            }.isSuccess
          withContext(Dispatchers.Main) {
            viewModel.onM3u8FallbackExportResult(success = success, displayLabel = fileName)
          }
        }
      }
    } else {
      null
    }

  val triggerAddSafFolder: () -> Unit = {
    pendingRegrantFolderUri = null
    if (onRequestSafFolderPicker != null) {
      onRequestSafFolderPicker()
    } else if (hasActivityResultOwner && safPickerLauncher != null) {
      safPickerLauncher.launch(null)
    } else {
      viewModel.onSelectMusicFolder()
    }
  }

  val triggerRequestMediaStorePermission: () -> Unit = {
    if (hasActivityResultOwner) {
      val permission =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          Manifest.permission.READ_MEDIA_AUDIO
        } else {
          Manifest.permission.READ_EXTERNAL_STORAGE
        }
      val granted =
        ContextCompat.checkSelfPermission(context, permission) ==
          PackageManager.PERMISSION_GRANTED
      if (granted) {
        viewModel.onStoragePermissionResult(true)
      } else {
        mediaStorePermissionLauncher?.launch(permission)
      }
    }
  }

  val triggerSelectMusicFolder: () -> Unit = {
    when {
      onRequestSafFolderPicker != null -> onRequestSafFolderPicker()
      storageBackend == StorageBackend.MEDIA_STORE && hasActivityResultOwner ->
        triggerRequestMediaStorePermission()
      else -> triggerAddSafFolder()
    }
  }

  val hasLinkedRoots = linkedRoots.isNotEmpty()

  val renderSettingsHost: @Composable () -> Unit = {
    SettingsHostScreen(
      route = uiState.settingsRoute,
      appPreferences = appPreferences,
      dspSettings = dspSettings,
      storageBackend = storageBackend,
      managedSafFolders = managedSafFolders,
      scanState = libraryScanState,
      availableSkins = availableSkins,
      activeSkinId = activeSkin.id,
      activeSkinName = availableSkins.firstOrNull { it.id == activeSkin.id }?.displayName ?: activeSkin.displayName,
      skinSettings = skinSettings,
      userPresetCount = userEqPresets.size,
      autoEqRuleCount = userAutoEqRules.size,
      activeEqPresetName = structuralPlaybackState.equalizer.activePresetName,
      userEqPresets = userEqPresets,
      autoEqRules = userAutoEqRules,
      currentTrack = structuralPlaybackState.currentTrack,
      pendingMigrationDialog = uiState.pendingMigrationDialog,
      onNavigate = viewModel::navigateSettings,
      onBack = viewModel::navigateBackInSettings,
      onUpdatePreferences = viewModel::updateAppPreferences,
      onSelectMusicSource = viewModel::selectMusicSource,
      onAddMusicFolder = triggerAddSafFolder,
      onRegrantFolder = { folder ->
        pendingRegrantFolderUri = folder.uriString
        if (hasActivityResultOwner && safPickerLauncher != null) {
          safPickerLauncher.launch(null)
        } else {
          viewModel.regrantSafRoot(folder.uriString, folder.uriString)
        }
      },
      onRemoveFolder = { folder -> viewModel.removeSafRoot(folder.uriString) },
      onRetryAudioPermission = triggerRequestMediaStorePermission,
      onOpenAppPermissionSettings = {
        runCatching {
          val intent =
            Intent(
              Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
              Uri.fromParts("package", context.packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          context.startActivity(intent)
        }
      },
      onRescanLibrary = viewModel::rescanMusicLibrary,
      onSetTrackTransitionMode = viewModel::setTrackTransitionMode,
      onSetCrossfadeDurationSec = viewModel::setCrossfadeDurationSec,
      onSetReplayGainMode = viewModel::setReplayGainMode,
      onSetReplayGainPreampDb = viewModel::setReplayGainPreampDb,
      onApplyEqPreset = viewModel::applyEqPreset,
      onResetEqFlat = viewModel::resetEqToFlat,
      onImportEqfClick = {
        pendingImportSlot = ImportSlot.EQ_PRESET_EQF
        importDocLauncher?.launch(arrayOf("*/*"))
      },
      onExportEqfClick = {
        val baseName =
          structuralPlaybackState.equalizer.activePresetName
            .ifBlank { "droidamp_eq" }
            .replace(FILE_NAME_SANITIZE_REGEX, "_")
        val suggested = "$baseName.eqf"
        pendingBinaryExport = suggested to viewModel.encodeCurrentEqAsEqfBytes()
        exportBinaryDocLauncher?.launch(suggested)
      },
      onSaveAutoEqForTrack = viewModel::saveAutoEqRuleForTrack,
      onSaveAutoEqForFolder = viewModel::saveAutoEqRuleForFolder,
      onDeleteUserEqPreset = viewModel::deleteUserEqPreset,
      onDeleteUserAutoEqRule = viewModel::deleteUserAutoEqRule,
      onSelectSkin = viewModel::selectSkin,
      onImportSkinClick = {
        pendingImportSlot = ImportSlot.SKIN_WSZ
        importSkinLauncher?.launch(arrayOf("*/*"))
      },
      onDeleteImportedSkin = viewModel::deleteImportedSkin,
      onSetLegacyRenderMode = viewModel::setLegacySkinRenderMode,
      onSetAutoContrastGuard = viewModel::setAutoContrastGuard,
      onImportIniClick = {
        pendingImportSlot = ImportSlot.MIGRATION_INI
        importDocLauncher?.launch(arrayOf("*/*"))
      },
      onExportIniClick = {
        val fileName = "winamp.ini"
        pendingBinaryExport =
          fileName to viewModel.exportWinampIniText().toByteArray(Charsets.UTF_8)
        exportBinaryDocLauncher?.launch(fileName)
      },
      onImportQ1Click = {
        pendingImportSlot = ImportSlot.MIGRATION_Q1
        importDocLauncher?.launch(arrayOf("*/*"))
      },
      onExportQ1Click = {
        val fileName = "winamp.q1"
        pendingBinaryExport = fileName to viewModel.exportWinampQ1Bytes()
        exportBinaryDocLauncher?.launch(fileName)
      },
      onImportQ2Click = {
        pendingImportSlot = ImportSlot.MIGRATION_Q2
        importDocLauncher?.launch(arrayOf("*/*"))
      },
      onExportQ2Click = {
        val fileName = "winamp.q2"
        pendingBinaryExport = fileName to viewModel.exportWinampQ2Bytes()
        exportBinaryDocLauncher?.launch(fileName)
      },
      onConfirmIniImport = viewModel::confirmIniMigration,
      onConfirmQ1Import = viewModel::confirmQ1Migration,
      onConfirmQ2Import = viewModel::confirmQ2Migration,
      onDismissMigrationDialog = viewModel::dismissMigrationDialog,
      onResetAllSettings = viewModel::resetAllSettingsToDefaults,
      peqProfiles = peqProfiles,
      parametricEqState = parametricEqState,
      deviceAudioBindings = deviceAudioBindings,
      activeOutputDevice = activeOutputDevice,
      usbDacRouteStatus = usbDacRouteStatus,
      loudnessScanProgress = loudnessScanProgress,
      onSetReplayGainUntaggedPreampDb = viewModel::setReplayGainUntaggedPreampDb,
      onSetReplayGainPreventClipping = viewModel::setReplayGainPreventClipping,
      onSetSmartQueueLoudnessScanEnabled = viewModel::setSmartQueueLoudnessScanEnabled,
      onStartLibraryLoudnessScan = viewModel::startLibraryLoudnessScan,
      onCancelLibraryLoudnessScan = viewModel::cancelLibraryLoudnessScan,
      onClearLoudnessCache = viewModel::clearLoudnessCache,
      onSetLimiterEnabled = viewModel::setLimiterEnabled,
      onSetOutputDitherMode = viewModel::setOutputDitherMode,
      onSetAbTrueBypassEnabled = viewModel::setAbTrueBypassEnabled,
      onSetAbBypassLoudnessMatched = viewModel::setAbBypassLoudnessMatched,
      onSetBs2bPreset = viewModel::setBs2bPreset,
      onSetBs2bCustomParameters = viewModel::setBs2bCustomParameters,
      onSetBs2bHeadphonesOnly = viewModel::setBs2bHeadphonesOnly,
      onSetUsbDacOutputMode = viewModel::setUsbDacOutputMode,
      onSetPeqEnabled = viewModel::setPeqEnabled,
      onSetPeqPreampDb = viewModel::setPeqPreampDb,
      onApplyAutoHeadroomToPeq = viewModel::applyAutoHeadroomToPeq,
      onUpdatePeqBands = viewModel::updatePeqBands,
      onApplyPeqProfile = viewModel::applyPeqProfile,
      onDeletePeqProfile = viewModel::deletePeqProfile,
      onImportAutoEqTxtClick = {
        pendingImportSlot = ImportSlot.AUTO_EQ_TXT
        importDocLauncher?.launch(arrayOf("text/*", "*/*"))
      },
      onBindCurrentDevice = { viewModel.bindCurrentDeviceToCurrentSetup() },
      onDeleteDeviceBinding = viewModel::deleteDeviceBinding,
      onRefreshSkins = viewModel::refreshAvailableSkins,
      diagnosticRuntimeSummary =
        DiagnosticRuntimeSummary(
          storageBackend = storageBackend.name,
          activeSkinId = activeSkin.id,
          activeSkinName =
            availableSkins.firstOrNull { it.id == activeSkin.id }?.displayName ?: activeSkin.displayName,
          playbackStatus = structuralPlaybackState.status.name,
          queueSize = structuralPlaybackState.queue.size,
          dspSummary =
            "EQ=${if (structuralPlaybackState.equalizer.enabled) "ON" else "OFF"} " +
              "PEQ=${if (parametricEqState.enabled) "ON" else "OFF"} " +
              "RG=${dspSettings.replayGainMode.name} " +
              "BS2B=${dspSettings.bs2bPreset.name} " +
              "LIM=${if (dspSettings.limiterEnabled) "ON" else "OFF"} " +
              "XFADE=${dspSettings.crossfadeSeconds}s " +
              "OUT=${activeOutputDevice.type.name} " +
              "DAC=${dspSettings.usbDacOutputMode.name}",
        ),
      onDiagnosticFeedback = viewModel::showDiagnosticStatusBanner,
    )
  }

  LaunchedEffect(uiState.statusBanner) {
    if (uiState.statusBanner != null) {
      delay(3_500L)
      viewModel.dismissStatusBanner()
    }
  }

  LaunchedEffect(uiState.queueUndoBanner?.id) {
    val bannerId = uiState.queueUndoBanner?.id
    if (bannerId != null) {
      delay(5_000L)
      viewModel.dismissQueueUndoBanner(bannerId)
    }
  }

  BackHandler(enabled = uiState.isSettingsOpen || uiState.isSheetExpanded) {
    when {
      uiState.isSettingsOpen -> viewModel.navigateBackInSettings()
      else -> viewModel.onBackPressedInExpandedSheet()
    }
  }

  val isDarkSystemTheme = isSystemInDarkTheme()
  val statusBarTopDp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
  val reducedMotion = rememberReducedMotionEnabled()
  val motionLabRuntime =
    remember(reducedMotion, appPreferences.hapticFeedbackEnabled) {
      MotionLabRuntime(
        reducedMotion = reducedMotion,
        hapticFeedbackEnabled = appPreferences.hapticFeedbackEnabled,
      )
    }

  @OptIn(ExperimentalFoundationApi::class)
  CompositionLocalProvider(
    LocalDroidAmpSkin provides activeSkin,
    LocalMotionLab provides motionLabRuntime,
    LocalOverscrollFactory provides null,
  ) {
    val currentSkin = LocalDroidAmpSkin.current
    val currentMotionLab = LocalMotionLab.current
    val latestMotionLab by rememberUpdatedState(currentMotionLab)
    BoxWithConstraints(
      modifier =
        modifier
          .fillMaxSize()
          .background(currentSkin.chassis.windowBackground),
    ) {
      val fullHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
      val statusBarTopPx = with(density) { statusBarTopDp.toPx() }
      val minBrowserHeightPx = with(density) { 180.dp.toPx() }
      var instrumentHeightPx by remember { mutableFloatStateOf((fullHeightPx - minBrowserHeightPx).coerceAtLeast(1f)) }

      // Maximum vertical pan distance leaves the expanded browser titlebar cleanly below the status bar
      val maxPanPx =
        (instrumentHeightPx - statusBarTopPx).coerceIn(1f, (fullHeightPx - minBrowserHeightPx).coerceAtLeast(1f))

      val droidHaptics = rememberDroidAmpHaptics(appPreferences.hapticFeedbackEnabled)
      val settingsBumpPx = with(density) { 160.dp.toPx() }
      var settingsPullRawPx by remember { mutableFloatStateOf(0f) }
      var panCloseFromSettings by remember { mutableStateOf(false) }
      var isUserDraggingPan by remember { mutableStateOf(false) }
      var lastObservedExpanded by remember { mutableStateOf(uiState.isSheetExpanded) }
      var suppressStatePanAnim by remember { mutableStateOf(false) }
      val panVelocityTracker = remember { VelocityTracker() }
      var cumulativePanTrackPx by remember { mutableFloatStateOf(0f) }

      LaunchedEffect(uiState.isSettingsOpen) {
        if (!uiState.isSettingsOpen) {
          settingsPullRawPx = 0f
        } else {
          panCloseFromSettings = false
        }
      }

      val isPullingPastSettingsBump = uiState.isSettingsOpen && settingsPullRawPx >= settingsBumpPx
      LaunchedEffect(isPullingPastSettingsBump) {
        if (isPullingPastSettingsBump) {
          droidHaptics.performDetentSnap()
        }
      }

      // Stereo-Tower Camera Pan offset:
      // 0f        = Resting (Main Deck + EQ + live Queue/Library below)
      // maxPanPx  = Expanded (Main Deck + EQ smoothly panned up behind status bar scrim)
      val panOffsetPx = remember { Animatable(0f) }

      LaunchedEffect(uiState.isSheetExpanded, maxPanPx) {
        if (suppressStatePanAnim) {
          suppressStatePanAnim = false
          lastObservedExpanded = uiState.isSheetExpanded
          return@LaunchedEffect
        }
        val target = if (uiState.isSheetExpanded) maxPanPx else 0f
        val motion = latestMotionLab
        when {
          motion.reducedMotion ||
            (motion.rackPanVelocityEnabled && uiState.isSheetExpanded && lastObservedExpanded && !isUserDraggingPan) -> {
            panOffsetPx.snapTo(target)
          }

          panCloseFromSettings -> {
            panOffsetPx.animateTo(
              targetValue = target,
              animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            )
          }

          motion.rackPanVelocityEnabled -> {
            panOffsetPx.animateTo(
              targetValue = target,
              animationSpec = DroidAmpMotion.RackPanSpring,
            )
          }

          else -> {
            panOffsetPx.animateTo(
              targetValue = target,
              animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            )
          }
        }
        lastObservedExpanded = uiState.isSheetExpanded
      }

      LaunchedEffect(uiState.isSheetExpanded, uiState.isSettingsOpen, panOffsetPx.isRunning) {
        if (!uiState.isSettingsOpen && !uiState.isSheetExpanded && !panOffsetPx.isRunning) {
          panCloseFromSettings = false
        }
      }

      // Drag delta is screen-space Y (negative = dragging finger UP -> increases panOffsetPx)
      val onStereoPanDelta: (Float) -> Unit = { dragDeltaY ->
        if (!isUserDraggingPan) {
          isUserDraggingPan = true
          panVelocityTracker.resetTracking()
          cumulativePanTrackPx = panOffsetPx.value
          panVelocityTracker.addPosition(SystemClock.uptimeMillis(), Offset(0f, cumulativePanTrackPx))
        }
        val effectiveDelta =
          if (uiState.isSettingsOpen) {
            val prevRaw = settingsPullRawPx
            val nextRaw = (prevRaw + dragDeltaY).coerceAtLeast(0f)
            settingsPullRawPx = nextRaw
            if (nextRaw < settingsBumpPx && prevRaw < settingsBumpPx) {
              dragDeltaY * 0.22f
            } else {
              dragDeltaY
            }
          } else {
            dragDeltaY
          }
        cumulativePanTrackPx -= effectiveDelta
        panVelocityTracker.addPosition(SystemClock.uptimeMillis(), Offset(0f, cumulativePanTrackPx))
        val next = (panOffsetPx.value - effectiveDelta).coerceIn(0f, maxPanPx)
        scope.launch(Dispatchers.Main.immediate) {
          panOffsetPx.snapTo(next)
        }
      }

      val onStereoPanFinished: (Float, Float) -> Unit = { totalDragY, fallbackVelocityY ->
        isUserDraggingPan = false
        val motion = latestMotionLab
        val wasInSettings = uiState.isSettingsOpen
        val trackedVel = panVelocityTracker.calculateVelocity().y
        val panVelPxPerSec =
          if (abs(trackedVel) >= 1f) trackedVel else -fallbackVelocityY
        val progress = (panOffsetPx.value / maxPanPx).coerceIn(0f, 1f)
        val shouldExpand =
          if (wasInSettings) {
            val crossedBump = settingsPullRawPx >= settingsBumpPx || totalDragY >= settingsBumpPx
            settingsPullRawPx = 0f
            !crossedBump
          } else if (uiState.isSheetExpanded) {
            val flickDown = motion.rackPanVelocityEnabled && panVelPxPerSec < -1100f
            !(progress < 0.82f || totalDragY > 80f || flickDown)
          } else {
            val flickUp = motion.rackPanVelocityEnabled && panVelPxPerSec > 1100f
            progress > 0.18f || totalDragY < -64f || flickUp
          }
        val target = if (shouldExpand) maxPanPx else 0f
        if (shouldExpand != uiState.isSheetExpanded) {
          suppressStatePanAnim = true
        }
        if (shouldExpand) {
          panCloseFromSettings = false
          viewModel.expandSheetRememberedMode()
        } else {
          if (wasInSettings) {
            panCloseFromSettings = true
          }
          viewModel.collapseSheet()
        }
        scope.launch {
          when {
            motion.reducedMotion -> panOffsetPx.snapTo(target)
            wasInSettings ->
              panOffsetPx.animateTo(
                targetValue = target,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
              )
            motion.rackPanVelocityEnabled ->
              panOffsetPx.animateTo(
                targetValue = target,
                animationSpec = DroidAmpMotion.RackPanSpring,
                initialVelocity = panVelPxPerSec.coerceIn(-5500f, 5500f),
              )
            else ->
              panOffsetPx.animateTo(
                targetValue = target,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
              )
          }
        }
      }

      // 2-Finger Deck Gesture Feedback Controllers (Option A: Right -> Next, Left -> Prev; 2-finger double-tap -> Play/Pause)
      val deckNudgePx = remember { Animatable(0f) }
      val deckSwipeCharge = remember { Animatable(0f) }
      val deckVfdFlash = remember { Animatable(0f) }
      val deckGlyphScale = remember { Animatable(1f) }
      var forcedDeckButton by remember { mutableStateOf<TransportIconType?>(null) }
      var deckGestureMarquee by remember { mutableStateOf<String?>(null) }
      var buttonEchoJob by remember { mutableStateOf<Job?>(null) }
      var marqueeClearJob by remember { mutableStateOf<Job?>(null) }
      val latestPlaybackStatus by rememberUpdatedState(structuralPlaybackState.status)
      val maxDeckNudgePx = with(density) { 10.dp.toPx() }

      val triggerButtonEcho: (TransportIconType, Long) -> Unit = { icon, durationMs ->
        buttonEchoJob?.cancel()
        forcedDeckButton = icon
        buttonEchoJob =
          scope.launch {
            delay(durationMs)
            forcedDeckButton = null
          }
      }

      val showGestureBanner: (String, Long) -> Unit = { banner, durationMs ->
        marqueeClearJob?.cancel()
        deckGestureMarquee = banner
        marqueeClearJob =
          scope.launch {
            delay(durationMs)
            if (deckGestureMarquee == banner) {
              deckGestureMarquee = null
            }
          }
      }

      // Top Stereo Section: status-bar spacer + Main Deck + Collapsible EQ + non-interactive swipe buffer
      // Translates smoothly UP behind the adaptive status-bar scrim as the user pans (ADR-023 / ADR-024)
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .offset { IntOffset(0, (-panOffsetPx.value.coerceIn(0f, maxPanPx)).roundToInt()) }
            .onGloballyPositioned { coords ->
              val h = coords.size.height.toFloat()
              if (h > 0f) instrumentHeightPx = h
            }
            .deckTwoFingerGestures(
              enabled = appPreferences.deckGesturesEnabled && !uiState.isSheetExpanded && !uiState.isSettingsOpen,
              onSwipeProgress = { dxPx, thresholdPx ->
                val charge = (dxPx / thresholdPx).coerceIn(-1f, 1f)
                if (!latestMotionLab.reducedMotion) {
                  scope.launch {
                    deckNudgePx.snapTo((dxPx * 0.14f).coerceIn(-maxDeckNudgePx, maxDeckNudgePx))
                    deckSwipeCharge.snapTo(charge)
                  }
                }
                deckGestureMarquee = if (dxPx >= 0f) ">> NEXT TRACK" else "<< PREV TRACK"
              },
              onSwipeCommitNext = {
                viewModel.next()
                droidHaptics.performDetentSnap()
                scope.launch {
                  deckSwipeCharge.snapTo(0f)
                  if (latestMotionLab.reducedMotion) {
                    deckNudgePx.snapTo(0f)
                  } else {
                    deckNudgePx.animateTo(0f, DroidAmpMotion.DetentSnapSpring)
                  }
                }
                triggerButtonEcho(TransportIconType.NEXT, 90L)
                showGestureBanner(">> NEXT TRACK", 550L)
              },
              onSwipeCommitPrev = {
                viewModel.previous()
                droidHaptics.performDetentSnap()
                scope.launch {
                  deckSwipeCharge.snapTo(0f)
                  if (latestMotionLab.reducedMotion) {
                    deckNudgePx.snapTo(0f)
                  } else {
                    deckNudgePx.animateTo(0f, DroidAmpMotion.DetentSnapSpring)
                  }
                }
                triggerButtonEcho(TransportIconType.PREV, 90L)
                showGestureBanner("<< PREV TRACK", 550L)
              },
              onSwipeCancelled = {
                scope.launch {
                  deckSwipeCharge.snapTo(0f)
                  if (latestMotionLab.reducedMotion) {
                    deckNudgePx.snapTo(0f)
                  } else {
                    deckNudgePx.animateTo(0f, DroidAmpMotion.DetentSnapSpring)
                  }
                }
                deckGestureMarquee = null
              },
              onDoubleTapPlayPause = {
                val wasPlaying = latestPlaybackStatus == PlaybackStatus.PLAYING
                if (wasPlaying) {
                  viewModel.pause()
                  triggerButtonEcho(TransportIconType.PAUSE, 75L)
                  showGestureBanner("❚❚ PAUSE", 550L)
                } else {
                  viewModel.play()
                  triggerButtonEcho(TransportIconType.PLAY, 75L)
                  showGestureBanner("▶ PLAY", 550L)
                }
                droidHaptics.performDetentSnap()
                if (!latestMotionLab.reducedMotion) {
                  scope.launch {
                    deckVfdFlash.snapTo(1f)
                    deckVfdFlash.animateTo(
                      targetValue = 0f,
                      animationSpec = tween(durationMillis = 220, easing = DroidAmpMotion.VfdPhosphorDecayEasing),
                    )
                  }
                  scope.launch {
                    deckGlyphScale.snapTo(1.28f)
                    deckGlyphScale.animateTo(
                      targetValue = 1f,
                      animationSpec = spring(dampingRatio = 0.84f, stiffness = 1300f),
                    )
                  }
                }
              },
            )
            .drawWithContent {
              drawContent()
              val charge = deckSwipeCharge.value
              if (abs(charge) > 0.01f) {
                val progress = abs(charge).coerceIn(0f, 1f)
                val topY = statusBarTopPx.coerceIn(0f, size.height)
                val spanH = (size.height - topY).coerceAtLeast(1f)
                val barH = spanH * progress
                val barTop = topY + (spanH - barH) * 0.5f
                val barW = 3.5.dp.toPx()
                val glowW = 10.dp.toPx()
                // Origin edge: swiping Right (Next, charge > 0) fills LEFT edge; swiping Left (Prev) fills RIGHT edge
                val barLeft = if (charge > 0f) 0f else (size.width - barW).coerceAtLeast(0f)
                val glowLeft = if (charge > 0f) 0f else (size.width - glowW).coerceAtLeast(0f)
                drawRect(
                  color = currentSkin.vfd.phosphorBright.copy(alpha = 0.18f * progress),
                  topLeft = Offset(glowLeft, barTop),
                  size = Size(glowW, barH),
                )
                drawRect(
                  color = currentSkin.vfd.phosphorBright,
                  topLeft = Offset(barLeft, barTop),
                  size = Size(barW, barH),
                )
              }
            },
      ) {
        Box(modifier = Modifier.fillMaxWidth().statusBarsPadding())
        DeckPlaybackSlot(
          playbackStateState = playbackStateState,
          visualizerFrameState = visualizerFrameState,
          isEqVisible = uiState.isEqVisible,
          isSheetExpanded = uiState.isSheetExpanded,
          viewModel = viewModel,
          onSignalPathClick = { showSignalPathInspector = true },
          gestureVisualState =
            DeckGestureVisualState(
              chassisNudgePxProvider = { deckNudgePx.value },
              swipeChargeProvider = { deckSwipeCharge.value },
              vfdFlashAlphaProvider = { deckVfdFlash.value },
              statusGlyphScaleProvider = { deckGlyphScale.value },
              forcedPressedButton = forcedDeckButton,
              marqueeOverride = deckGestureMarquee,
            ),
        )

        AnimatedVisibility(
          visible = uiState.isEqVisible,
          enter =
            when {
              currentMotionLab.reducedMotion -> EnterTransition.None
              currentMotionLab.rackPanVelocityEnabled ->
                expandVertically(
                  animationSpec = DroidAmpMotion.EqShutterSpring,
                  expandFrom = Alignment.Top,
                ) + fadeIn(tween(durationMillis = 110))
              else -> expandVertically()
            },
          exit =
            when {
              currentMotionLab.reducedMotion -> ExitTransition.None
              currentMotionLab.rackPanVelocityEnabled ->
                shrinkVertically(
                  animationSpec = DroidAmpMotion.EqShutterSpring,
                  shrinkTowards = Alignment.Top,
                ) + fadeOut(tween(durationMillis = 90))
              else -> shrinkVertically()
            },
        ) {
          val userPresetNames =
            remember(userEqPresets) {
              userEqPresets.map { it.name.trim().lowercase(Locale.ROOT) }.toSet()
            }
          EqualizerPanel(
            eqState = structuralPlaybackState.equalizer,
            onToggleEnabled = viewModel::toggleEqEnabled,
            onToggleAuto = viewModel::toggleEqAuto,
            onPreampChange = viewModel::setPreampDb,
            onBandChange = viewModel::setEqBandDb,
            onApplyPreset = viewModel::applyEqPreset,
            availablePresets = uiState.availableEqPresets,
            userPresetNames = userPresetNames,
            autoEqStatusReadout = uiState.autoEqFeedbackMessage,
            sliderBankHeight = 132.dp,
            onCheckPresetConflict = viewModel::checkEqPresetConflict,
            onSavePreset = viewModel::saveCurrentEqCurveAsPreset,
            onResetFlat = viewModel::resetEqToFlat,
            onManagePresetsClick = viewModel::openEqPresetsSettings,
          )
        }

        // Non-interactive chassis bezel buffer separating EQ bottom from Queue/Library titlebar
        Box(
          modifier =
            Modifier
              .fillMaxWidth()
              .height(currentSkin.metrics.sheetSwipeBufferHeight)
              .background(currentSkin.chassis.panelSurfaceAlt),
        )
      }

      // Bottom Stereo Section: Always-live, always-interactive Queue / Library Panel
      // Docked directly beneath the bezel buffer and grows seamlessly to full height as the tower pans up
      Box(
        modifier =
          Modifier
            .fillMaxWidth()
            .offset {
              val currentPan = panOffsetPx.value.coerceIn(0f, maxPanPx)
              val browserTopPx = (instrumentHeightPx - currentPan).coerceAtLeast(statusBarTopPx)
              IntOffset(0, browserTopPx.roundToInt())
            }
            .layout { measurable, boxConstraints ->
              val currentPan = panOffsetPx.value.coerceIn(0f, maxPanPx)
              val browserTopPx = (instrumentHeightPx - currentPan).coerceAtLeast(statusBarTopPx)
              val targetH =
                (fullHeightPx - browserTopPx)
                  .coerceAtLeast(minBrowserHeightPx)
                  .roundToInt()
                  .coerceIn(boxConstraints.minHeight, boxConstraints.maxHeight)
              val placeable =
                measurable.measure(
                  boxConstraints.copy(minHeight = targetH, maxHeight = targetH),
                )
              layout(placeable.width, placeable.height) {
                placeable.placeRelative(0, 0)
              }
            },
      ) {
        UnifiedQueueLibraryPanel(
          isExpanded = uiState.isSheetExpanded,
          sheetMode = uiState.sheetMode,
          hasLinkedRoots = hasLinkedRoots,
          playbackState = sheetPlaybackState,
          positionMsProvider = { playbackStateState.value.positionMs },
          selectedPlaylistIndices = uiState.selectedPlaylistIndices,
          showJumpFilter = uiState.showJumpFilter,
          jumpFilterQuery = uiState.jumpFilterQuery,
          activeMicroMenu = uiState.activeMicroMenu,
          showClearQueueConfirm = uiState.showClearQueueConfirm,
          libraryViewLevel = uiState.libraryViewLevel,
          folderContents = uiState.folderContents,
          playlists = uiState.playlists,
          selectedLibraryTrackIds = uiState.selectedLibraryTrackIds,
          selectedPlaylistId = uiState.selectedLibraryPlaylistId,
          libraryFeedbackBanner = uiState.libraryFeedbackBanner,
          queueFeedbackPulseCount = uiState.queueFeedbackPulseCount,
          onToggleExpand = viewModel::toggleSheetExpanded,
          onDragDelta = onStereoPanDelta,
          onDragFinished = onStereoPanFinished,
          canPullDownToCollapse = { panOffsetPx.value > 0.5f },
          isMidPan = { panOffsetPx.value > 0.5f && panOffsetPx.value < maxPanPx - 0.5f },
          panProgressProvider = { (panOffsetPx.value / maxPanPx).coerceIn(0f, 1f) },
          onSelectMusicFolder = triggerSelectMusicFolder,
          onSwitchSheetMode = viewModel::switchSheetMode,
          onPlaylistTrackClick = viewModel::onPlaylistTrackClick,
          onPlaylistTrackDoubleClick = viewModel::onPlaylistTrackDoubleClick,
          onMoveTrackUp = { idx -> viewModel.movePlaylistTracksStep(idx, -1) },
          onMoveTrackDown = { idx -> viewModel.movePlaylistTracksStep(idx, 1) },
          onJumpFilterChange = viewModel::onJumpFilterQueryChange,
          onToggleJumpFilter = viewModel::toggleJumpFilter,
          onOpenMicroMenu = viewModel::openMicroMenu,
          onDismissMicroMenu = viewModel::dismissMicroMenu,
          onRemoveSelected = viewModel::removeSelectedPlaylistTracks,
          onCropSelected = viewModel::cropSelectedPlaylistTracks,
          onRequestClearQueue = viewModel::requestClearQueue,
          onConfirmClearQueue = viewModel::confirmClearQueue,
          onDismissClearQueueConfirm = viewModel::dismissClearQueueConfirm,
          onSortQueue = viewModel::sortPlaylist,
          onReverseQueue = viewModel::reversePlaylist,
          onRandomizeQueue = viewModel::randomizePlaylist,
          onNewQueue = viewModel::requestClearQueue,
          onSavePlaylist = viewModel::openSavePlaylistDialog,
          onLoadPlaylist = viewModel::onLoadPlaylistShortcut,
          onOpenLibraryRoot = viewModel::openLibraryRoot,
          onOpenLibraryFolders = viewModel::openLibraryFolders,
          onOpenLibraryPlaylists = viewModel::openLibraryPlaylists,
          onNavigateUp = viewModel::navigateFolderUp,
          onOpenFolder = viewModel::openFolder,
          onPlayFolder = viewModel::playFolderAsPlaylist,
          onEnqueueFolder = viewModel::enqueueFolder,
          onPlayCurrentFolder = viewModel::playCurrentFolder,
          onEnqueueCurrentFolder = viewModel::enqueueCurrentFolder,
          onToggleLibraryTrackSelection = viewModel::toggleLibraryTrackSelection,
          onPlayLibraryTrack = viewModel::playSingleLibraryTrack,
          onEnqueueLibraryTrack = viewModel::enqueueSingleLibraryTrack,
          onSelectLibraryPlaylist = viewModel::selectLibraryPlaylist,
          onPlayLibraryPlaylist = viewModel::playSavedPlaylist,
          onEnqueueLibraryPlaylist = viewModel::enqueueSavedPlaylist,
          onPlayPrimaryLibrarySelection = viewModel::playPrimaryLibrarySelection,
          onEnqueuePrimaryLibrarySelection = viewModel::enqueuePrimaryLibrarySelection,
          onClearLibrarySelection = viewModel::clearLibrarySelection,
          onPrev = viewModel::previous,
          onPlay = viewModel::play,
          onPause = viewModel::pause,
          onStop = viewModel::stop,
          onNext = viewModel::next,
          onMoveTrack = viewModel::movePlaylistTrack,
          onMoveTracksStep = viewModel::movePlaylistTracksStep,
          queueTapAction = appPreferences.queueTapAction,
          hapticFeedbackEnabled = appPreferences.hapticFeedbackEnabled,
          isSettingsOpen = uiState.isSettingsOpen,
          isExitingSettingsArmed = isPullingPastSettingsBump,
          onOpenSettings = viewModel::toggleSettings,
          settingsContent = { renderSettingsHost() },
        )
      }

      // Adaptive light/dark translucent scrim over the Android status bar so EQ/Deck gliding
      // behind the top bar preserves crystal-clear contrast for system icons (ADR-024).
      val scrimBase = if (isDarkSystemTheme) Color.Black else Color.White
      val scrimBrush =
        remember(scrimBase) {
          Brush.verticalGradient(
            colorStops =
              arrayOf(
                0.0f to scrimBase.copy(alpha = 0.84f),
                0.62f to scrimBase.copy(alpha = 0.52f),
                1.0f to Color.Transparent,
              ),
          )
        }
      Box(
        modifier =
          Modifier
            .fillMaxWidth()
            .height(statusBarTopDp + 16.dp)
            .align(Alignment.TopCenter)
            .background(scrimBrush),
      )

      val activeUndoBanner = uiState.queueUndoBanner
      val activeStatusBanner = uiState.statusBanner
      if (activeUndoBanner != null || !activeStatusBanner.isNullOrBlank()) {
        val bottomClearance = if (uiState.isSheetExpanded) 120.dp else 48.dp
        HardwarePanel(
          modifier =
            Modifier
              .align(Alignment.BottomCenter)
              .fillMaxWidth()
              .navigationBarsPadding()
              .padding(start = 10.dp, end = 10.dp, bottom = bottomClearance),
        ) {
          RecessedWell(
            modifier = Modifier.fillMaxWidth().padding(4.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              if (activeUndoBanner != null) {
                Text(
                  text = activeUndoBanner.message,
                  style = currentSkin.typography.vfdInfo,
                  color = currentSkin.vfd.phosphorBright,
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.weight(1f),
                )
                BeveledButton(
                  label = "UNDO",
                  onClick = viewModel::undoLastQueueAction,
                  highlighted = true,
                  contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                )
                BeveledButton(
                  label = "✕",
                  onClick = { viewModel.dismissQueueUndoBanner(activeUndoBanner.id) },
                  contentDescription = "Dismiss undo banner",
                  contentPadding = PaddingValues(horizontal = 7.dp, vertical = 5.dp),
                )
              } else if (!activeStatusBanner.isNullOrBlank()) {
                Text(
                  text = activeStatusBanner,
                  style = currentSkin.typography.vfdInfo,
                  color = currentSkin.vfd.phosphorBright,
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.weight(1f),
                )
                BeveledButton(
                  label = "✕",
                  onClick = viewModel::dismissStatusBanner,
                  contentDescription = "Dismiss status banner",
                  contentPadding = PaddingValues(horizontal = 7.dp, vertical = 5.dp),
                )
              }
            }
          }
        }
      }

      if (uiState.showSavePlaylistDialog) {
        SavePlaylistDialog(
          totalTrackCount = structuralPlaybackState.queue.size,
          totalDurationMs = structuralPlaybackState.totalQueueDurationMs,
          selectedTrackCount = uiState.selectedPlaylistIndices.size,
          existingPlaylistNames = uiState.playlists.map { it.name }.toSet(),
          onDismiss = viewModel::dismissSavePlaylistDialog,
          onConfirmSave = { baseName, format, selectedOnly ->
            viewModel.saveQueueAsPlaylist(
              baseName = baseName,
              format = format,
              selectedOnly = selectedOnly,
              onNeedDocumentPickerFallback =
                if (hasActivityResultOwner && createM3u8Launcher != null) {
                  { fileName, content ->
                    pendingM3u8Export = fileName to content
                    createM3u8Launcher.launch(fileName)
                  }
                } else {
                  null
                },
            )
          },
        )
      }

      val activeNotice = skinRecoveryNotice
      if (activeNotice != null) {
        SkinRecoveryDialog(
          notice = activeNotice,
          onDismiss = viewModel::dismissSkinRecoveryNotice,
          onRetrySafeBootSkin = viewModel::retrySafeBootSkin,
          onRevertPartialSkin = viewModel::revertPartialSkin,
          onUseRawOgColors = viewModel::useRawOgColorsForSkin,
          onResolveDuplicate = viewModel::resolveDuplicateSkinImport,
          onConfirmWrongSlotRedirect = viewModel::confirmWrongSlotRedirect,
        )
      }

      val activePlaybackNotice = playbackRecoveryNotice
      if (activePlaybackNotice is PlaybackRecoveryNotice.MissingTrackSkipped) {
        PlaybackRecoveryDialog(
          notice = activePlaybackNotice,
          onRemoveMissingTrack = viewModel::removeMissingTrack,
          onDismiss = viewModel::dismissPlaybackRecoveryNotice,
        )
      }

      if (showSignalPathInspector && AudiophileFeatureFlags.ENABLE_SIGNAL_PATH_INSPECTOR) {
        SignalPathInspectorPopup(
          snapshot = signalPathSnapshot,
          abTrueBypassEnabled = dspSettings.abTrueBypassEnabled,
          abBypassLoudnessMatched = dspSettings.abBypassLoudnessMatched,
          onToggleAbBypass = viewModel::setAbTrueBypassEnabled,
          onToggleAbLoudnessMatch = viewModel::setAbBypassLoudnessMatched,
          onOpenAudiophileSettings = viewModel::openAudiophileSettings,
          onDismiss = { showSignalPathInspector = false },
        )
      }
    }
  }
}

@Composable
private fun DeckPlaybackSlot(
  playbackStateState: State<PlaybackState>,
  visualizerFrameState: State<com.droidamp.player.domain.model.VisualizerFrame>,
  isEqVisible: Boolean,
  isSheetExpanded: Boolean,
  viewModel: DroidAmpViewModel,
  onSignalPathClick: () -> Unit,
  gestureVisualState: DeckGestureVisualState,
) {
  MainDeckPanel(
    playbackState = playbackStateState.value,
    visualizerFrameProvider = { visualizerFrameState.value },
    isEqVisible = isEqVisible,
    isSheetExpanded = isSheetExpanded,
    onToggleTimeMode = viewModel::toggleTimeDisplayMode,
    onCycleVisualizerMode = viewModel::cycleVisualizerMode,
    onVolumeChange = viewModel::setVolume,
    onBalanceChange = viewModel::setBalance,
    onSeekTo = viewModel::seekTo,
    onPrev = viewModel::previous,
    onPlay = viewModel::play,
    onPause = viewModel::pause,
    onStop = viewModel::stop,
    onNext = viewModel::next,
    onEject = viewModel::onEjectPressed,
    onToggleShuffle = viewModel::toggleShuffle,
    onCycleRepeat = viewModel::cycleRepeatMode,
    onToggleEqVisible = viewModel::toggleEqVisible,
    onTogglePlaylistSheet = viewModel::onQueueButtonPressed,
    onClearClipIndicator = viewModel::clearClipIndicator,
    onSignalPathClick = onSignalPathClick,
    gestureVisualState = gestureVisualState,
  )
}

@Preview(showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun DroidAmpRackPreview() {
  CompositionLocalProvider(LocalDroidAmpSkin provides ClassicDroidAmpSkin) {
    val holder: PreviewDroidAmpViewModel = viewModel {
      PreviewDroidAmpViewModel(FakeMusicSourceRepository(startLinked = false))
    }
    DroidAmpRackScreen(viewModel = holder.delegate)
  }
}
