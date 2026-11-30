package com.droidamp.player.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.droidamp.player.ui.components.DroidAmpMotion
import com.droidamp.player.ui.components.LocalMotionLab
import com.droidamp.player.audio.audiophile.DeviceAudioBinding
import com.droidamp.player.audio.audiophile.LoudnessScanProgress
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.PeqBand
import com.droidamp.player.audio.audiophile.PeqProfile
import com.droidamp.player.audio.audiophile.UsbDacRouteStatus
import com.droidamp.player.audio.service.AudioOutputDeviceInfo
import com.droidamp.player.diagnostics.DiagnosticRuntimeSummary
import com.droidamp.player.domain.contract.AutoEqRule
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.Bs2bPreset
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.EqPreset
import com.droidamp.player.domain.model.LibraryScanState
import com.droidamp.player.domain.model.ManagedSafFolder
import com.droidamp.player.domain.model.OutputDitherMode
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.domain.model.StorageBackend
import com.droidamp.player.domain.model.UsbDacOutputMode
import com.droidamp.player.interop.IniAnalysisResult
import com.droidamp.player.interop.Q1AnalysisResult
import com.droidamp.player.interop.Q2AnalysisResult
import com.droidamp.player.skin.SkinEntry
import com.droidamp.player.skin.SkinRenderMode
import com.droidamp.player.skin.SkinSettingsState
import com.droidamp.player.storage.AppPreferences
import com.droidamp.player.storage.TrackTransitionMode

@Composable
fun SettingsHostScreen(
  route: SettingsRoute,
  appPreferences: AppPreferences,
  dspSettings: DspSettings,
  storageBackend: StorageBackend,
  managedSafFolders: List<ManagedSafFolder>,
  scanState: LibraryScanState,
  availableSkins: List<SkinEntry>,
  activeSkinId: String,
  activeSkinName: String,
  skinSettings: SkinSettingsState,
  userPresetCount: Int,
  autoEqRuleCount: Int,
  activeEqPresetName: String,
  userEqPresets: List<EqPreset>,
  autoEqRules: List<AutoEqRule>,
  currentTrack: AudioTrack?,
  pendingMigrationDialog: PendingMigrationDialog?,
  onNavigate: (SettingsRoute) -> Unit,
  onBack: () -> Unit,
  onUpdatePreferences: ((AppPreferences) -> AppPreferences) -> Unit,
  onSelectMusicSource: (StorageBackend) -> Unit,
  onAddMusicFolder: () -> Unit,
  onRegrantFolder: (ManagedSafFolder) -> Unit,
  onRemoveFolder: (ManagedSafFolder) -> Unit,
  onRetryAudioPermission: () -> Unit,
  onOpenAppPermissionSettings: () -> Unit,
  onRescanLibrary: () -> Unit,
  onSetTrackTransitionMode: (TrackTransitionMode) -> Unit,
  onSetCrossfadeDurationSec: (Int) -> Unit,
  onSetReplayGainMode: (ReplayGainMode) -> Unit,
  onSetReplayGainPreampDb: (Float) -> Unit,
  onApplyEqPreset: (EqPreset) -> Unit,
  onResetEqFlat: () -> Unit,
  onImportEqfClick: () -> Unit,
  onExportEqfClick: () -> Unit,
  onSaveAutoEqForTrack: (AudioTrack) -> Unit,
  onSaveAutoEqForFolder: (AudioTrack) -> Unit,
  onDeleteUserEqPreset: (String) -> Unit,
  onDeleteUserAutoEqRule: (String) -> Unit,
  onSelectSkin: (String) -> Unit,
  onImportSkinClick: () -> Unit,
  onDeleteImportedSkin: (SkinEntry) -> Unit,
  onSetLegacyRenderMode: (SkinRenderMode) -> Unit,
  onSetAutoContrastGuard: (Boolean) -> Unit,
  onImportIniClick: () -> Unit,
  onExportIniClick: () -> Unit,
  onImportQ1Click: () -> Unit,
  onExportQ1Click: () -> Unit,
  onImportQ2Click: () -> Unit,
  onExportQ2Click: () -> Unit,
  onConfirmIniImport: (IniAnalysisResult) -> Unit,
  onConfirmQ1Import: (Q1AnalysisResult, Boolean) -> Unit,
  onConfirmQ2Import: (Q2AnalysisResult, Boolean) -> Unit,
  onDismissMigrationDialog: () -> Unit,
  onResetAllSettings: () -> Unit,
  modifier: Modifier = Modifier,
  peqProfiles: List<PeqProfile> = emptyList(),
  parametricEqState: ParametricEqState = ParametricEqState(),
  deviceAudioBindings: List<DeviceAudioBinding> = emptyList(),
  activeOutputDevice: AudioOutputDeviceInfo = AudioOutputDeviceInfo.PHONE_SPEAKER,
  usbDacRouteStatus: UsbDacRouteStatus = UsbDacRouteStatus(),
  loudnessScanProgress: LoudnessScanProgress = LoudnessScanProgress(),
  onSetReplayGainUntaggedPreampDb: (Float) -> Unit = {},
  onSetReplayGainPreventClipping: (Boolean) -> Unit = {},
  onSetSmartQueueLoudnessScanEnabled: (Boolean) -> Unit = {},
  onStartLibraryLoudnessScan: () -> Unit = {},
  onCancelLibraryLoudnessScan: () -> Unit = {},
  onClearLoudnessCache: () -> Unit = {},
  onSetLimiterEnabled: (Boolean) -> Unit = {},
  onSetOutputDitherMode: (OutputDitherMode) -> Unit = {},
  onSetAbTrueBypassEnabled: (Boolean) -> Unit = {},
  onSetAbBypassLoudnessMatched: (Boolean) -> Unit = {},
  onSetBs2bPreset: (Bs2bPreset) -> Unit = {},
  onSetBs2bCustomParameters: (Int, Float) -> Unit = { _, _ -> },
  onSetBs2bHeadphonesOnly: (Boolean) -> Unit = {},
  onSetUsbDacOutputMode: (UsbDacOutputMode) -> Unit = {},
  onSetPeqEnabled: (Boolean) -> Unit = {},
  onSetPeqPreampDb: (Float) -> Unit = {},
  onApplyAutoHeadroomToPeq: () -> Unit = {},
  onUpdatePeqBands: (List<PeqBand>) -> Unit = {},
  onApplyPeqProfile: (PeqProfile) -> Unit = {},
  onDeletePeqProfile: (String) -> Unit = {},
  onImportAutoEqTxtClick: () -> Unit = {},
  onBindCurrentDevice: () -> Unit = {},
  onDeleteDeviceBinding: (String) -> Unit = {},
  onRefreshSkins: () -> Unit = {},
  diagnosticRuntimeSummary: DiagnosticRuntimeSummary? = null,
  onDiagnosticFeedback: (String) -> Unit = {},
) {
  val motionLab = LocalMotionLab.current

  val renderRoute: @Composable (SettingsRoute) -> Unit = { targetRoute ->
    when (targetRoute) {
      SettingsRoute.MAIN ->
        SettingsScreen(
          appPreferences = appPreferences,
          dspSettings = dspSettings,
          storageBackend = storageBackend,
          managedSafFolders = managedSafFolders,
          scanState = scanState,
          activeSkinName = activeSkinName,
          availableSkins = availableSkins,
          activeSkinId = activeSkinId,
          skinSettings = skinSettings,
          onSelectSkin = onSelectSkin,
          onImportSkinClick = onImportSkinClick,
          onDeleteImportedSkin = onDeleteImportedSkin,
          onSetLegacyRenderMode = onSetLegacyRenderMode,
          onSetAutoContrastGuard = onSetAutoContrastGuard,
          onRefreshSkins = onRefreshSkins,
          onUpdatePreferences = onUpdatePreferences,
          onSelectMusicSource = onSelectMusicSource,
          onAddMusicFolder = onAddMusicFolder,
          onRetryAudioPermission = onRetryAudioPermission,
          onOpenAppPermissionSettings = onOpenAppPermissionSettings,
          onRescanLibrary = onRescanLibrary,
          onSetTrackTransitionMode = onSetTrackTransitionMode,
          onSetCrossfadeDurationSec = onSetCrossfadeDurationSec,
          onSetReplayGainMode = onSetReplayGainMode,
          onSetReplayGainPreampDb = onSetReplayGainPreampDb,
          onNavigate = onNavigate,
          onBack = onBack,
          showBackButton = true,
          userPresetCount = userPresetCount,
          autoEqRuleCount = autoEqRuleCount,
          loudnessScanProgress = loudnessScanProgress,
          parametricEqState = parametricEqState,
          activeOutputDevice = activeOutputDevice,
          usbDacRouteStatus = usbDacRouteStatus,
          onSetReplayGainUntaggedPreampDb = onSetReplayGainUntaggedPreampDb,
          onSetReplayGainPreventClipping = onSetReplayGainPreventClipping,
          onSetSmartQueueLoudnessScanEnabled = onSetSmartQueueLoudnessScanEnabled,
          onStartLibraryLoudnessScan = onStartLibraryLoudnessScan,
          onCancelLibraryLoudnessScan = onCancelLibraryLoudnessScan,
          onClearLoudnessCache = onClearLoudnessCache,
          modifier = modifier,
        )

      SettingsRoute.AUDIOPHILE_DSP ->
        AudiophileSettingsScreen(
          dspSettings = dspSettings,
          parametricEqState = parametricEqState,
          activeOutputDevice = activeOutputDevice,
          usbDacRouteStatus = usbDacRouteStatus,
          onSetLimiterEnabled = onSetLimiterEnabled,
          onSetOutputDitherMode = onSetOutputDitherMode,
          onSetAbTrueBypassEnabled = onSetAbTrueBypassEnabled,
          onSetAbBypassLoudnessMatched = onSetAbBypassLoudnessMatched,
          onSetBs2bPreset = onSetBs2bPreset,
          onSetBs2bCustomParameters = onSetBs2bCustomParameters,
          onSetBs2bHeadphonesOnly = onSetBs2bHeadphonesOnly,
          onSetUsbDacOutputMode = onSetUsbDacOutputMode,
          onOpenParametricEq = { onNavigate(SettingsRoute.PARAMETRIC_EQ) },
          onBack = onBack,
          modifier = modifier,
        )

      SettingsRoute.PARAMETRIC_EQ ->
        ParametricEqSettingsScreen(
          parametricEqState = parametricEqState,
          peqProfiles = peqProfiles,
          deviceBindings = deviceAudioBindings,
          activeOutputDevice = activeOutputDevice,
          onSetPeqEnabled = onSetPeqEnabled,
          onSetPeqPreampDb = onSetPeqPreampDb,
          onApplyAutoHeadroom = onApplyAutoHeadroomToPeq,
          onUpdateBands = onUpdatePeqBands,
          onApplyProfile = onApplyPeqProfile,
          onDeleteProfile = onDeletePeqProfile,
          onImportAutoEqTxt = onImportAutoEqTxtClick,
          onBindCurrentDevice = onBindCurrentDevice,
          onDeleteDeviceBinding = onDeleteDeviceBinding,
          onBack = onBack,
          modifier = modifier,
        )

      SettingsRoute.SKINS ->
        SkinBrowserScreen(
          availableSkins = availableSkins,
          activeSkinId = activeSkinId,
          skinSettings = skinSettings,
          onSelectSkin = onSelectSkin,
          onImportSkinClick = onImportSkinClick,
          onDeleteImportedSkin = onDeleteImportedSkin,
          onSetLegacyRenderMode = onSetLegacyRenderMode,
          onSetAutoContrastGuard = onSetAutoContrastGuard,
          onBack = onBack,
          modifier = modifier,
        )

      SettingsRoute.MANAGE_FOLDERS ->
        ManageFoldersScreen(
          folders = managedSafFolders,
          onAddFolder = onAddMusicFolder,
          onRegrantFolder = onRegrantFolder,
          onRemoveFolder = onRemoveFolder,
          onBack = onBack,
          modifier = modifier,
        )

      SettingsRoute.EQ_PRESETS ->
        EqPresetsSettingsScreen(
          activePresetName = activeEqPresetName,
          userPresets = userEqPresets,
          autoEqRules = autoEqRules,
          currentTrack = currentTrack,
          pendingMigrationDialog = pendingMigrationDialog,
          onApplyPreset = onApplyEqPreset,
          onResetFlat = onResetEqFlat,
          onImportEqfClick = onImportEqfClick,
          onExportEqfClick = onExportEqfClick,
          onSaveAutoLoadForTrack = onSaveAutoEqForTrack,
          onSaveAutoLoadForFolder = onSaveAutoEqForFolder,
          onDeleteUserPreset = onDeleteUserEqPreset,
          onDeleteAutoRule = onDeleteUserAutoEqRule,
          onImportQ1Click = onImportQ1Click,
          onExportQ1Click = onExportQ1Click,
          onImportQ2Click = onImportQ2Click,
          onExportQ2Click = onExportQ2Click,
          onConfirmIniImport = onConfirmIniImport,
          onConfirmQ1Import = onConfirmQ1Import,
          onConfirmQ2Import = onConfirmQ2Import,
          onDismissMigrationDialog = onDismissMigrationDialog,
          onBack = onBack,
          modifier = modifier,
        )

      SettingsRoute.WINAMP_MIGRATION ->
        WinampMigrationScreen(
          userPresetCount = userPresetCount,
          autoEqRuleCount = autoEqRuleCount,
          pendingDialog = pendingMigrationDialog,
          onImportIniClick = onImportIniClick,
          onExportIniClick = onExportIniClick,
          onImportQ1Click = onImportQ1Click,
          onExportQ1Click = onExportQ1Click,
          onImportQ2Click = onImportQ2Click,
          onExportQ2Click = onExportQ2Click,
          onConfirmIniImport = onConfirmIniImport,
          onConfirmQ1Import = onConfirmQ1Import,
          onConfirmQ2Import = onConfirmQ2Import,
          onDismissMigrationDialog = onDismissMigrationDialog,
          onResetAllSettings = onResetAllSettings,
          onBack = onBack,
          modifier = modifier,
        )

      SettingsRoute.ABOUT ->
        AboutDroidAmpScreen(
          onBack = onBack,
          modifier = modifier,
          diagnosticRuntimeSummary = diagnosticRuntimeSummary,
          onDiagnosticFeedback = onDiagnosticFeedback,
        )
    }
  }

  if (motionLab.spatialNavEnabled) {
    AnimatedContent(
      targetState = route,
      label = "settingsRouteSlide",
      transitionSpec = {
        val pushingForward = settingsRouteDepth(targetState) >= settingsRouteDepth(initialState)
        if (pushingForward) {
          (
            slideInHorizontally(
              tween(durationMillis = 180, easing = DroidAmpMotion.MechanicalShutterEasing),
            ) { it / 3 } + fadeIn(tween(110))
          ) togetherWith (
            slideOutHorizontally(tween(durationMillis = 160)) { -it / 4 } + fadeOut(tween(90))
          )
        } else {
          (
            slideInHorizontally(
              tween(durationMillis = 170, easing = DroidAmpMotion.MechanicalShutterEasing),
            ) { -it / 3 } + fadeIn(tween(110))
          ) togetherWith (
            slideOutHorizontally(tween(durationMillis = 160)) { it / 4 } + fadeOut(tween(90))
          )
        }
      },
    ) { targetRoute ->
      renderRoute(targetRoute)
    }
  } else if (motionLab.reducedMotion) {
    AnimatedContent(
      targetState = route,
      label = "settingsRouteSnap",
      transitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
    ) { targetRoute ->
      renderRoute(targetRoute)
    }
  } else {
    renderRoute(route)
  }
}

private fun settingsRouteDepth(route: SettingsRoute): Int =
  when (route) {
    SettingsRoute.MAIN -> 0
    SettingsRoute.PARAMETRIC_EQ -> 2
    else -> 1
  }
