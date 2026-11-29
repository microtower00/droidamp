package com.droidamp.player.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.droidamp.player.audio.audiophile.AudiophileFeatureFlags
import com.droidamp.player.audio.audiophile.LoudnessScanProgress
import com.droidamp.player.audio.audiophile.ParametricEqState
import com.droidamp.player.audio.audiophile.UsbDacRouteStatus
import com.droidamp.player.audio.service.AudioOutputDeviceInfo
import com.droidamp.player.domain.model.Bs2bPreset
import com.droidamp.player.domain.model.DspSettings
import com.droidamp.player.domain.model.LibraryScanState
import com.droidamp.player.domain.model.ManagedSafFolder
import com.droidamp.player.domain.model.ReplayGainMode
import com.droidamp.player.domain.model.StorageBackend
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.skin.SkinEntry
import com.droidamp.player.skin.SkinRenderMode
import com.droidamp.player.skin.SkinSettingsState
import com.droidamp.player.storage.AppPreferences
import com.droidamp.player.storage.AudioBufferMode
import com.droidamp.player.storage.KeepScreenOnMode
import com.droidamp.player.storage.QueueTapAction
import com.droidamp.player.storage.StartupVolumeMode
import com.droidamp.player.storage.TrackTransitionMode
import com.droidamp.player.storage.VolumeKeyMode
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.LocalMotionLab
import com.droidamp.player.ui.components.SliderTrackStyle
import java.util.Locale
import kotlin.math.roundToInt

enum class SettingsRoute {
  MAIN,
  SKINS,
  MANAGE_FOLDERS,
  EQ_PRESETS,
  AUDIOPHILE_DSP,
  PARAMETRIC_EQ,
  WINAMP_MIGRATION,
  ABOUT,
}

private enum class SettingsAccordion {
  CONTROLS,
  MUSIC_LIBRARY,
  APPEARANCE,
  AUDIO_PLAYBACK,
  DATA_ABOUT,
}

@Composable
fun SettingsScreen(
  appPreferences: AppPreferences,
  dspSettings: DspSettings,
  storageBackend: StorageBackend,
  managedSafFolders: List<ManagedSafFolder>,
  scanState: LibraryScanState,
  activeSkinName: String,
  onUpdatePreferences: ((AppPreferences) -> AppPreferences) -> Unit,
  onSelectMusicSource: (StorageBackend) -> Unit,
  onAddMusicFolder: () -> Unit,
  onRetryAudioPermission: () -> Unit,
  onOpenAppPermissionSettings: () -> Unit,
  onRescanLibrary: () -> Unit,
  onSetTrackTransitionMode: (TrackTransitionMode) -> Unit,
  onSetCrossfadeDurationSec: (Int) -> Unit,
  onSetReplayGainMode: (ReplayGainMode) -> Unit,
  onSetReplayGainPreampDb: (Float) -> Unit,
  onNavigate: (SettingsRoute) -> Unit,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
  showBackButton: Boolean = true,
  userPresetCount: Int = 0,
  autoEqRuleCount: Int = 0,
  loudnessScanProgress: LoudnessScanProgress = LoudnessScanProgress(),
  parametricEqState: ParametricEqState = ParametricEqState(),
  activeOutputDevice: AudioOutputDeviceInfo = AudioOutputDeviceInfo.PHONE_SPEAKER,
  usbDacRouteStatus: UsbDacRouteStatus = UsbDacRouteStatus(),
  onSetReplayGainUntaggedPreampDb: (Float) -> Unit = {},
  onSetReplayGainPreventClipping: (Boolean) -> Unit = {},
  onSetSmartQueueLoudnessScanEnabled: (Boolean) -> Unit = {},
  onStartLibraryLoudnessScan: () -> Unit = {},
  onCancelLibraryLoudnessScan: () -> Unit = {},
  onClearLoudnessCache: () -> Unit = {},
  availableSkins: List<SkinEntry> = emptyList(),
  activeSkinId: String = "",
  skinSettings: SkinSettingsState = SkinSettingsState(),
  onSelectSkin: (String) -> Unit = {},
  onImportSkinClick: () -> Unit = {},
  onDeleteImportedSkin: (SkinEntry) -> Unit = {},
  onSetLegacyRenderMode: (SkinRenderMode) -> Unit = {},
  onSetAutoContrastGuard: (Boolean) -> Unit = {},
  onRefreshSkins: () -> Unit = {},
) {
  val skin = LocalDroidAmpSkin.current
  var expandedAccordion by rememberSaveable { mutableStateOf<SettingsAccordion?>(null) }
  val toggleAccordion: (SettingsAccordion) -> Unit = { target ->
    val expanding = expandedAccordion != target
    expandedAccordion = if (expanding) target else null
    if (expanding && target == SettingsAccordion.APPEARANCE) {
      onRefreshSkins()
    }
  }

  SettingsSubScreenScaffold(
    title = "SETTINGS",
    onBack = onBack,
    showBackButton = showBackButton,
    showSubHeader = false,
    modifier = modifier,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxSize()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 8.dp, vertical = 6.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      val controlsSummary =
        buildString {
          append(
            if (appPreferences.volumeKeyMode == VolumeKeyMode.INDEPENDENT_DECK) {
              "Independent Vol"
            } else {
              "Sync Vol"
            },
          )
          append(if (appPreferences.hapticFeedbackEnabled) " · Haptics ON" else " · Haptics OFF")
          append(if (appPreferences.deckGesturesEnabled) " · Gestures ON" else " · Gestures OFF")
        }
      SettingsAccordionCard(
        title = "CONTROLS",
        summary = controlsSummary,
        isExpanded = expandedAccordion == SettingsAccordion.CONTROLS,
        onToggle = { toggleAccordion(SettingsAccordion.CONTROLS) },
      ) {
        SettingsSegmentedRow(
          title = "Hardware Volume Keys",
          subtitle = "Sync matches Android media volume; Independent controls DroidAmp's deck volume separately.",
          options =
            listOf(
              SegmentedOption(VolumeKeyMode.SYNC_SYSTEM, "Sync System"),
              SegmentedOption(VolumeKeyMode.INDEPENDENT_DECK, "Independent", isOg = true),
            ),
          selected = appPreferences.volumeKeyMode,
          onSelect = { mode -> onUpdatePreferences { it.copy(volumeKeyMode = mode) } },
        )
        SettingsDivider()
        SettingsToggleRow(
          title = "Pause on Disconnect",
          subtitle = "Pause when wired or Bluetooth headphones disconnect.",
          checked = appPreferences.pauseOnDisconnect,
          onCheckedChange = { enabled -> onUpdatePreferences { it.copy(pauseOnDisconnect = enabled) } },
        )
        SettingsDivider()
        SettingsToggleRow(
          title = "Auto-Resume on Reconnect",
          subtitle = "Resume when headphones reconnect after a pause.",
          checked = appPreferences.autoResumeOnReconnect,
          enabled = appPreferences.pauseOnDisconnect,
          onCheckedChange = { enabled -> onUpdatePreferences { it.copy(autoResumeOnReconnect = enabled) } },
        )
        SettingsDivider()
        SettingsSegmentedRow(
          title = "Keep Screen On",
          options =
            listOf(
              SegmentedOption(KeepScreenOnMode.OFF, "OFF"),
              SegmentedOption(KeepScreenOnMode.WHILE_PLAYING, "Playing"),
              SegmentedOption(KeepScreenOnMode.ALWAYS, "Always"),
            ),
          selected = appPreferences.keepScreenOnMode,
          onSelect = { mode -> onUpdatePreferences { it.copy(keepScreenOnMode = mode) } },
        )
        SettingsDivider()
        SettingsSegmentedRow(
          title = "Play Track in Queue",
          subtitle = "Double-Tap selects first and plays on second tap; Single-Tap plays immediately.",
          options =
            listOf(
              SegmentedOption(QueueTapAction.DOUBLE_TAP, "Double-Tap", isOg = true),
              SegmentedOption(QueueTapAction.SINGLE_TAP, "Single-Tap"),
            ),
          selected = appPreferences.queueTapAction,
          onSelect = { action -> onUpdatePreferences { it.copy(queueTapAction = action) } },
        )
        SettingsDivider()
        SettingsToggleRow(
          title = "Haptic Feedback",
          checked = appPreferences.hapticFeedbackEnabled,
          onCheckedChange = { enabled -> onUpdatePreferences { it.copy(hapticFeedbackEnabled = enabled) } },
        )
        SettingsDivider()
        SettingsToggleRow(
          title = "2-Finger Deck Gestures",
          subtitle = "Swipe right/left with 2 fingers on the deck for next/prev track; 2-finger double-tap to play/pause.",
          checked = appPreferences.deckGesturesEnabled,
          onCheckedChange = { enabled -> onUpdatePreferences { it.copy(deckGesturesEnabled = enabled) } },
        )
      }

      val accessibleFolders = managedSafFolders.count { it.isAccessible }
      val lostFolders = managedSafFolders.count { !it.isAccessible }
      val libraryActionNeeded =
        (storageBackend == StorageBackend.SAF && lostFolders > 0) ||
          (storageBackend != StorageBackend.SAF && !scanState.hasAudioPermission)
      val librarySummary =
        buildString {
          append(
            if (storageBackend == StorageBackend.SAF) {
              "Selected Folders ($accessibleFolders)"
            } else {
              "All Device Music"
            },
          )
          append(" · ${scanState.cachedTrackCount} tracks")
          if (scanState.isRefreshing) append(" · Scanning...")
        }
      SettingsAccordionCard(
        title = "MUSIC LIBRARY",
        summary = librarySummary,
        badgeText = if (libraryActionNeeded) "ACTION NEEDED" else null,
        badgeColor = skin.vfd.ledAmber,
        isExpanded = expandedAccordion == SettingsAccordion.MUSIC_LIBRARY,
        onToggle = { toggleAccordion(SettingsAccordion.MUSIC_LIBRARY) },
      ) {
        SettingsSegmentedRow(
          title = "Music Source",
          subtitle = "All Device Music scans your whole device; Selected Folders scans only folders you choose.",
          options =
            listOf(
              SegmentedOption(StorageBackend.MEDIA_STORE, "All Device Music"),
              SegmentedOption(StorageBackend.SAF, "Selected Folders"),
            ),
          selected = storageBackend,
          onSelect = onSelectMusicSource,
        )

        SettingsConditionalSlot(visible = storageBackend == StorageBackend.SAF) {
          SettingsDivider()
          val summary =
            when {
              managedSafFolders.isEmpty() -> "No folders linked yet"
              lostFolders > 0 -> "$accessibleFolders active · $lostFolders access lost"
              else -> "$accessibleFolders folders linked"
            }
          SettingsNavRow(
            title = "Manage Folders",
            valueSummary = summary,
            badgeText = if (lostFolders > 0) "ACTION NEEDED" else null,
            badgeColor = skin.vfd.ledAmber,
            onClick = { onNavigate(SettingsRoute.MANAGE_FOLDERS) },
          )
          if (managedSafFolders.isEmpty()) {
            BeveledButton(
              label = "+ ADD MUSIC FOLDER",
              onClick = onAddMusicFolder,
              highlighted = true,
              modifier = Modifier.fillMaxWidth().height(34.dp),
            )
          }
        }
        SettingsConditionalSlot(
          visible = storageBackend != StorageBackend.SAF && !scanState.hasAudioPermission,
        ) {
          SettingsDivider()
          Text(
            text = "Audio permission is required to read All Device Music.",
            style = skin.typography.microLabel,
            color = skin.vfd.ledAmber,
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            BeveledButton(
              label = "RETRY",
              onClick = onRetryAudioPermission,
              highlighted = true,
              modifier = Modifier.weight(1f).height(28.dp),
              contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            )
            BeveledButton(
              label = "APP SETTINGS",
              onClick = onOpenAppPermissionSettings,
              modifier = Modifier.weight(1f).height(28.dp),
              contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            )
          }
        }

        SettingsDivider()
        val scanSummary =
          if (scanState.isRefreshing) {
            "Scanning library (${scanState.cachedTrackCount} tracks)..."
          } else {
            val countLabel = if (scanState.cachedTrackCount == 1) "1 track" else "${scanState.cachedTrackCount} tracks"
            "$countLabel · Tap to rescan"
          }
        SettingsNavRow(
          title = "Rescan Library",
          valueSummary = scanSummary,
          actionLabel = "↻",
          onClick = onRescanLibrary,
        )
      }

      SettingsAccordionCard(
        title = "APPEARANCE",
        summary = "Skin: $activeSkinName",
        isExpanded = expandedAccordion == SettingsAccordion.APPEARANCE,
        onToggle = { toggleAccordion(SettingsAccordion.APPEARANCE) },
      ) {
        AppearanceSkinSelectorContent(
          availableSkins = availableSkins,
          activeSkinId = activeSkinId,
          skinSettings = skinSettings,
          onSelectSkin = onSelectSkin,
          onImportSkinClick = onImportSkinClick,
          onDeleteImportedSkin = onDeleteImportedSkin,
          onSetLegacyRenderMode = onSetLegacyRenderMode,
          onSetAutoContrastGuard = onSetAutoContrastGuard,
        )
      }

      val audiophileSummaryParts = buildList {
        if (dspSettings.abTrueBypassEnabled) add("A/B Bypass")
        if (dspSettings.limiterEnabled && AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER) add("Limiter")
        if (parametricEqState.enabled && AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ) add("PEQ")
        if (dspSettings.bs2bPreset != Bs2bPreset.OFF && AudiophileFeatureFlags.ENABLE_BS2B_CROSSFEED) {
          add("BS2B ${dspSettings.bs2bPreset.displayName}")
        }
        if (usbDacRouteStatus.isUsbDacConnected) {
          add("DAC ${usbDacRouteStatus.activeMode.name}")
        } else {
          add(activeOutputDevice.displayName)
        }
      }
      val transitionLabel =
        when (appPreferences.trackTransitionMode) {
          TrackTransitionMode.STANDARD -> "Standard"
          TrackTransitionMode.GAPLESS -> "Gapless"
          TrackTransitionMode.CROSSFADE -> "Crossfade ${appPreferences.crossfadeDurationSec}s"
        }
      val audioSummary =
        buildString {
          append("$transitionLabel · RG ${dspSettings.replayGainMode.name}")
          if (parametricEqState.enabled && AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ) {
            append(" · PEQ ON")
          }
          if (dspSettings.bs2bPreset != Bs2bPreset.OFF && AudiophileFeatureFlags.ENABLE_BS2B_CROSSFEED) {
            append(" · BS2B")
          }
        }
      SettingsAccordionCard(
        title = "AUDIO & PLAYBACK",
        summary = audioSummary,
        badgeText = if (usbDacRouteStatus.isBitPerfectActive) "BIT-PERFECT" else null,
        isExpanded = expandedAccordion == SettingsAccordion.AUDIO_PLAYBACK,
        onToggle = { toggleAccordion(SettingsAccordion.AUDIO_PLAYBACK) },
      ) {
        SettingsSegmentedRow(
          title = "Track Transition",
          options =
            listOf(
              SegmentedOption(TrackTransitionMode.STANDARD, "Standard"),
              SegmentedOption(TrackTransitionMode.GAPLESS, "Gapless"),
              SegmentedOption(TrackTransitionMode.CROSSFADE, "Crossfade"),
            ),
          selected = appPreferences.trackTransitionMode,
          onSelect = onSetTrackTransitionMode,
        )

        SettingsConditionalSlot(
          visible = appPreferences.trackTransitionMode == TrackTransitionMode.CROSSFADE,
        ) {
          SettingsDivider()
          val crossfadeSteps =
            (AppPreferences.MAX_CROSSFADE_DURATION_SEC - AppPreferences.MIN_CROSSFADE_DURATION_SEC)
              .coerceAtLeast(1)
          val secRange = crossfadeSteps.toFloat()
          val norm =
            (appPreferences.crossfadeDurationSec - AppPreferences.MIN_CROSSFADE_DURATION_SEC)
              .toFloat() / secRange
          SettingsSliderRow(
            title = "Crossfade Duration",
            valueLabel = "${appPreferences.crossfadeDurationSec}s",
            value0To1 = norm,
            stepCount = crossfadeSteps,
            hapticOnDetent = true,
            onValueChange = { frac ->
              val sec =
                (AppPreferences.MIN_CROSSFADE_DURATION_SEC + (frac * secRange).roundToInt())
                  .coerceIn(AppPreferences.MIN_CROSSFADE_DURATION_SEC, AppPreferences.MAX_CROSSFADE_DURATION_SEC)
              onSetCrossfadeDurationSec(sec)
            },
          )
        }

        SettingsDivider()
        SettingsSegmentedRow(
          title = "ReplayGain",
          options =
            listOf(
              SegmentedOption(ReplayGainMode.OFF, "OFF"),
              SegmentedOption(ReplayGainMode.TRACK, "Track"),
              SegmentedOption(ReplayGainMode.ALBUM, "Album"),
            ),
          selected = dspSettings.replayGainMode,
          onSelect = onSetReplayGainMode,
        )

        SettingsConditionalSlot(
          visible = dspSettings.replayGainMode != ReplayGainMode.OFF,
        ) {
          SettingsDivider()
          val clampedDb = dspSettings.replayGainPreampDb.coerceIn(-12f, 12f)
          val normPreamp = (clampedDb + 12f) / 24f
          SettingsSliderRow(
            title = "ReplayGain Preamp",
            valueLabel = "%+.1f dB".format(clampedDb),
            value0To1 = normPreamp,
            trackStyle = SliderTrackStyle.CENTER_BALANCE,
            stepCount = 48,
            hapticOnDetent = true,
            centerDetentHaptic = true,
            onDoubleTap = { onSetReplayGainPreampDb(0f) },
            onValueChange = { frac ->
              val snappedHalf = (((frac * 24f - 12f) * 2f).roundToInt() / 2f).coerceIn(-12f, 12f)
              onSetReplayGainPreampDb(snappedHalf)
            },
          )

          val untaggedClamped =
            dspSettings.replayGainUntaggedPreampDb.coerceIn(
              DspSettings.MIN_UNTAGGED_PREAMP_DB,
              DspSettings.MAX_UNTAGGED_PREAMP_DB,
            )
          val untaggedNorm =
            ((untaggedClamped - DspSettings.MIN_UNTAGGED_PREAMP_DB) /
              (DspSettings.MAX_UNTAGGED_PREAMP_DB - DspSettings.MIN_UNTAGGED_PREAMP_DB)).coerceIn(0f, 1f)
          SettingsSliderRow(
            title = "Untagged Track Preamp",
            valueLabel = String.format(Locale.US, "%+.1f dB", untaggedClamped),
            value0To1 = untaggedNorm,
            trackStyle = SliderTrackStyle.INTENSITY_RAMP,
            stepCount = 24,
            hapticOnDetent = true,
            onDoubleTap = { onSetReplayGainUntaggedPreampDb(DspSettings.DEFAULT_UNTAGGED_PREAMP_DB) },
            onValueChange = { frac ->
              val raw = DspSettings.MIN_UNTAGGED_PREAMP_DB + frac * (DspSettings.MAX_UNTAGGED_PREAMP_DB - DspSettings.MIN_UNTAGGED_PREAMP_DB)
              val snappedHalf = ((raw * 2f).roundToInt() / 2f).coerceIn(DspSettings.MIN_UNTAGGED_PREAMP_DB, DspSettings.MAX_UNTAGGED_PREAMP_DB)
              onSetReplayGainUntaggedPreampDb(snappedHalf)
            },
          )

          SettingsToggleRow(
            title = "Prevent Clipping",
            subtitle = "Caps positive ReplayGain boost below peak sample tags.",
            checked = dspSettings.replayGainPreventClipping,
            onCheckedChange = onSetReplayGainPreventClipping,
          )

          if (AudiophileFeatureFlags.ENABLE_EBU_R128_SCANNER) {
            SettingsToggleRow(
              title = "Smart Queue Pre-Scan",
              subtitle = "Automatically analyzes uncached upcoming queue tracks (-18 LUFS) before playback.",
              checked = dspSettings.smartQueueLoudnessScanEnabled,
              onCheckedChange = onSetSmartQueueLoudnessScanEnabled,
            )

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
              ) {
                Text(
                  text =
                    if (loudnessScanProgress.isScanning) {
                      "SCANNING (${loudnessScanProgress.completedCount}/${loudnessScanProgress.totalCount})"
                    } else {
                      "LIBRARY LOUDNESS SCANNER"
                    },
                  style = skin.typography.microLabel,
                  color = skin.chassis.labelText,
                )
                Text(
                  text =
                    if (loudnessScanProgress.isScanning) {
                      loudnessScanProgress.currentTrackTitle.ifBlank { "Analyzing..." }
                    } else {
                      "${loudnessScanProgress.cachedTrackCount} tracks cached · non-destructive"
                    },
                  style = skin.typography.microLabel,
                  color = skin.vfd.phosphorDim,
                  maxLines = 1,
                )
              }
              if (loudnessScanProgress.isScanning) {
                BeveledButton(
                  label = "CANCEL",
                  onClick = onCancelLibraryLoudnessScan,
                  modifier = Modifier.height(26.dp),
                  contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                )
              } else {
                if (loudnessScanProgress.cachedTrackCount > 0) {
                  BeveledButton(
                    label = "CLEAR",
                    onClick = onClearLoudnessCache,
                    modifier = Modifier.height(26.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                  )
                }
                BeveledButton(
                  label = "SCAN LIBRARY",
                  onClick = onStartLibraryLoudnessScan,
                  modifier = Modifier.height(26.dp),
                  contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                )
              }
            }
          }
        }

        SettingsDivider()
        SettingsSegmentedRow(
          title = "Audio Buffer",
          subtitle = "Low Latency (75–150 ms) makes EQ updates ~4× snappier; switch to Standard if you hear crackles.",
          options =
            listOf(
              SegmentedOption(AudioBufferMode.LOW_LATENCY, "Low Latency"),
              SegmentedOption(AudioBufferMode.STANDARD, "Standard"),
            ),
          selected = appPreferences.audioBufferMode,
          onSelect = { mode -> onUpdatePreferences { it.copy(audioBufferMode = mode) } },
        )

        SettingsDivider()
        val presetLabel = if (userPresetCount == 1) "1 custom" else "$userPresetCount custom"
        val rulesLabel = if (autoEqRuleCount == 1) "1 Auto-EQ rule" else "$autoEqRuleCount Auto-EQ rules"
        SettingsNavRow(
          title = "EQ Presets & Auto-EQ",
          valueSummary = "$presetLabel · $rulesLabel",
          onClick = { onNavigate(SettingsRoute.EQ_PRESETS) },
        )

        if (AudiophileFeatureFlags.ENABLE_FLOAT_PIPELINE ||
          AudiophileFeatureFlags.ENABLE_PARAMETRIC_EQ ||
          AudiophileFeatureFlags.ENABLE_BS2B_CROSSFEED ||
          AudiophileFeatureFlags.ENABLE_USB_BIT_PERFECT ||
          AudiophileFeatureFlags.ENABLE_SOFT_KNEE_LIMITER
        ) {
          SettingsDivider()
          SettingsNavRow(
            title = "Audiophile & DSP",
            valueSummary = audiophileSummaryParts.joinToString(" · "),
            badgeText = if (usbDacRouteStatus.isBitPerfectActive) "BIT-PERFECT" else null,
            onClick = { onNavigate(SettingsRoute.AUDIOPHILE_DSP) },
          )
        }

        SettingsDivider()
        SettingsSegmentedRow(
          title = "Startup Volume",
          options =
            listOf(
              SegmentedOption(StartupVolumeMode.REMEMBER_LAST, "Remember Last"),
              SegmentedOption(StartupVolumeMode.CLASSIC_80_PERCENT, "Classic 80%", isOg = true),
            ),
          selected = appPreferences.startupVolumeMode,
          onSelect = { mode -> onUpdatePreferences { it.copy(startupVolumeMode = mode) } },
        )
      }

      SettingsAccordionCard(
        title = "DATA & ABOUT",
        summary = "Winamp Migration · Backup · GPL-3.0",
        isExpanded = expandedAccordion == SettingsAccordion.DATA_ABOUT,
        onToggle = { toggleAccordion(SettingsAccordion.DATA_ABOUT) },
      ) {
        SettingsNavRow(
          title = "Winamp Migration & Backup",
          valueSummary = "Import or export .ini, .q1, .q2 · Reset defaults",
          onClick = { onNavigate(SettingsRoute.WINAMP_MIGRATION) },
        )
        SettingsDivider()
        SettingsNavRow(
          title = "About DroidAmp",
          valueSummary = "GPL-3.0-or-later · 100% Offline · Open-Source Credits",
          onClick = { onNavigate(SettingsRoute.ABOUT) },
        )
      }
    }
  }
}

@Composable
private fun SettingsConditionalSlot(
  visible: Boolean,
  content: @Composable () -> Unit,
) {
  val motionLab = LocalMotionLab.current
  when {
    motionLab.reducedMotion -> {
      AnimatedVisibility(
        visible = visible,
        enter = EnterTransition.None,
        exit = ExitTransition.None,
      ) {
        Column(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          content()
        }
      }
    }

    motionLab.spatialNavEnabled -> {
      AnimatedVisibility(
        visible = visible,
        enter =
          expandVertically(
            animationSpec =
              spring(
                dampingRatio = 0.95f,
                stiffness = 1000f,
                visibilityThreshold = IntSize.VisibilityThreshold,
              ),
          ) + fadeIn(tween(110)),
        exit =
          shrinkVertically(
            animationSpec =
              spring(
                dampingRatio = 0.95f,
                stiffness = 1000f,
                visibilityThreshold = IntSize.VisibilityThreshold,
              ),
          ) + fadeOut(tween(90)),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          content()
        }
      }
    }

    visible -> content()
  }
}
