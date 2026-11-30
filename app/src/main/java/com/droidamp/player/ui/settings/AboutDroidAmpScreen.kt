package com.droidamp.player.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import com.droidamp.player.diagnostics.DiagnosticRuntimeSummary
import com.droidamp.player.diagnostics.DroidAmpDiagnostics
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.ui.components.BeveledButton
import com.droidamp.player.ui.components.RecessedWell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val REPO_URL = "https://github.com/microtower00/droidamp"

@Composable
fun AboutDroidAmpScreen(
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
  diagnosticRuntimeSummary: DiagnosticRuntimeSummary? = null,
  onDiagnosticFeedback: (String) -> Unit = {},
) {
  val skin = LocalDroidAmpSkin.current
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val hasActivityResultOwner = LocalActivityResultRegistryOwner.current != null
  var lastCrashSummary by remember { mutableStateOf("No crash log recorded.") }
  var pendingDiagnosticExportText by remember { mutableStateOf<String?>(null) }

  LaunchedEffect(context) {
    val log = DroidAmpDiagnostics.readLastCrashLog(context)
    lastCrashSummary =
      if (log.isNullOrBlank()) {
        "No crash log recorded."
      } else {
        log.lineSequence()
          .firstOrNull { it.startsWith("Exception:") || it.startsWith("TimestampUtc:") }
          ?: log.lineSequence().firstOrNull().orEmpty()
      }
  }

  val exportDiagnosticLauncher =
    if (hasActivityResultOwner) {
      rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val text = pendingDiagnosticExportText
        pendingDiagnosticExportText = null
        if (uri != null && text != null) {
          scope.launch(Dispatchers.IO) {
            val saved =
              runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                  out.write(text.toByteArray(Charsets.UTF_8))
                  out.flush()
                }
              }.isSuccess
            withContext(Dispatchers.Main) {
              onDiagnosticFeedback(
                if (saved) "EXPORTED DIAGNOSTIC REPORT" else "DIAGNOSTIC EXPORT FAILED",
              )
            }
          }
        }
      }
    } else {
      null
    }

  val buildReport: suspend () -> String = {
    val runtime =
      diagnosticRuntimeSummary
        ?: DiagnosticRuntimeSummary(
          storageBackend = "unknown",
          activeSkinId = skin.id,
          activeSkinName = skin.displayName,
          playbackStatus = "unknown",
          queueSize = 0,
          dspSummary = "unknown",
        )
    DroidAmpDiagnostics.buildDiagnosticReport(context, runtime)
  }

  val versionSummary =
    remember(context) {
      runCatching {
        val pkgInfo =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
              context.packageName,
              PackageManager.PackageInfoFlags.of(0L),
            )
          } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
          }
        val code = PackageInfoCompat.getLongVersionCode(pkgInfo)
        val name = pkgInfo.versionName ?: "0.2.0"
        "v$name (Build $code)"
      }.getOrDefault("v0.2.0")
    }

  SettingsSubScreenScaffold(
    title = "ABOUT DROIDAMP",
    onBack = onBack,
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
      SettingsSectionHeader(title = "APPLICATION & PRIVACY")
      SettingsCardWell {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
              text = "DROIDAMP AUDIO PLAYER",
              style = skin.typography.buttonLabel,
              color = skin.chassis.labelText,
            )
            Text(
              text = versionSummary,
              style = skin.typography.microLabel,
              color = skin.vfd.phosphorDim,
            )
          }
          RecessedWell(contentPadding = PaddingValues(horizontal = 6.dp, vertical = 3.dp)) {
            Text(
              text = "100% OFFLINE",
              style = skin.typography.microLabel,
              color = skin.vfd.phosphorBright,
            )
          }
        }
        Text(
          text = "Zero network, telemetry, analytics, or microphone permissions.",
          style = skin.typography.microLabel,
          color = skin.chassis.labelMuted,
        )
      }

      SettingsSectionHeader(title = "LICENSE & SOURCE CODE")
      SettingsCardWell {
        Text(
          text = "GNU GENERAL PUBLIC LICENSE V3.0 OR LATER",
          style = skin.typography.buttonLabel,
          color = skin.chassis.labelText,
        )
        Text(
          text = "Free, copyleft open-source software. Classic 1999 Winamp hardware fidelity meets Android.",
          style = skin.typography.microLabel,
          color = skin.chassis.labelMuted,
        )
        SettingsDivider()
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "GITHUB REPOSITORY",
              style = skin.typography.buttonLabel,
              color = skin.chassis.labelText,
            )
            Text(
              text = "github.com/microtower00/droidamp",
              style = skin.typography.microLabel,
              color = skin.vfd.phosphorPrimary,
            )
          }
          BeveledButton(
            label = "OPEN",
            onClick = {
              runCatching {
                val intent =
                  Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                  }
                context.startActivity(intent)
              }
            },
            modifier = Modifier.height(28.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
          )
        }
      }

      SettingsSectionHeader(title = "OPEN-SOURCE CREDITS")
      SettingsCardWell {
        val credits =
          listOf(
            "AndroidX Core KTX & Lifecycle" to "Apache-2.0",
            "Jetpack Compose Foundation & UI" to "Apache-2.0",
            "AndroidX Media3 (ExoPlayer & MediaSession)" to "Apache-2.0",
            "Jetpack DataStore Preferences" to "Apache-2.0",
            "AndroidX DocumentFile & Activity" to "Apache-2.0",
          )
        credits.forEachIndexed { index, (lib, license) ->
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = lib,
              style = skin.typography.microLabel,
              color = skin.chassis.labelText,
              modifier = Modifier.weight(1f),
            )
            Text(
              text = license,
              style = skin.typography.microLabel,
              color = skin.vfd.phosphorDim,
            )
          }
          if (index < credits.lastIndex) {
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(skin.chassis.divider))
          }
        }
      }

      SettingsSectionHeader(title = "DIAGNOSTICS & CRASH LOG")
      SettingsCardWell {
        Text(
          text = "Offline ring-buffer diagnostics stored locally only. Zero analytics or network transmission.",
          style = skin.typography.microLabel,
          color = skin.chassis.labelMuted,
        )
        RecessedWell(
          modifier = Modifier.fillMaxWidth(),
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
        ) {
          Text(
            text = lastCrashSummary,
            style = skin.typography.microLabel,
            color = skin.vfd.phosphorDim,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          BeveledButton(
            label = "COPY REPORT",
            onClick = {
              scope.launch {
                val report = buildReport()
                val clipboard =
                  context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val copied =
                  if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("DroidAmp Diagnostic Report", report))
                    true
                  } else {
                    false
                  }
                onDiagnosticFeedback(
                  if (copied) "DIAGNOSTIC REPORT COPIED" else "CLIPBOARD UNAVAILABLE",
                )
              }
            },
            highlighted = true,
            modifier = Modifier.weight(1f).height(30.dp),
          )
          BeveledButton(
            label = "EXPORT LOG",
            onClick = {
              if (exportDiagnosticLauncher == null) {
                onDiagnosticFeedback("EXPORT UNAVAILABLE IN PREVIEW")
              } else {
                scope.launch {
                  pendingDiagnosticExportText = buildReport()
                  exportDiagnosticLauncher.launch("droidamp-diagnostic-report.txt")
                }
              }
            },
            modifier = Modifier.weight(1f).height(30.dp),
          )
        }
      }
    }
  }
}
