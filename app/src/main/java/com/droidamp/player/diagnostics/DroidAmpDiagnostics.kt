package com.droidamp.player.diagnostics

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.droidamp.player.interop.ByteStoreGateway
import com.droidamp.player.interop.FileByteStoreGateway
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class DiagnosticRuntimeSummary(
  val storageBackend: String,
  val activeSkinId: String,
  val activeSkinName: String,
  val playbackStatus: String,
  val queueSize: Int,
  val dspSummary: String,
)

/**
 * Pure-Kotlin offline diagnostic ring buffer + crash log writer backed by [ByteStoreGateway].
 * Never touches the network and performs zero synchronous disk I/O during [install] or startup.
 */
class DiagnosticsLogStore(
  private val gateway: ByteStoreGateway,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val nowMsProvider: () -> Long = System::currentTimeMillis,
) {
  private val lock = Any()
  private val breadcrumbs = ArrayDeque<String>(MAX_BREADCRUMBS + 1)

  fun recordBreadcrumb(
    category: String,
    message: String,
  ) {
    val cleanCat = sanitizeLine(category, 24).ifEmpty { "EVENT" }
    val cleanMsg = sanitizeLine(message, 160)
    val line = "${formatIsoUtc(nowMsProvider())} [$cleanCat] $cleanMsg"
    synchronized(lock) {
      if (breadcrumbs.size >= MAX_BREADCRUMBS) {
        breadcrumbs.removeFirst()
      }
      breadcrumbs.addLast(line)
    }
  }

  fun recentBreadcrumbs(): List<String> =
    synchronized(lock) {
      breadcrumbs.toList()
    }

  /**
   * Synchronous bounded crash persistence used exclusively inside [Thread.UncaughtExceptionHandler].
   */
  fun recordUncaughtCrashSync(
    threadName: String,
    throwable: Throwable,
  ) {
    val stackWriter = StringWriter(2048)
    throwable.printStackTrace(PrintWriter(stackWriter))
    val crumbs = recentBreadcrumbs()
    val payload =
      buildString(4096) {
        appendLine("DroidAmp Offline Crash Log")
        appendLine("TimestampUtc: ${formatIsoUtc(nowMsProvider())}")
        appendLine("Thread: ${sanitizeLine(threadName, 64)}")
        appendLine("Exception: ${throwable::class.java.name}: ${sanitizeLine(throwable.message.orEmpty(), 200)}")
        appendLine()
        appendLine("Recent Breadcrumbs (${crumbs.size}):")
        if (crumbs.isEmpty()) {
          appendLine("  (none)")
        } else {
          crumbs.forEach { appendLine("  $it") }
        }
        appendLine()
        appendLine("Stack Trace:")
        append(stackWriter.toString())
      }
    val rawBytes = payload.toByteArray(Charsets.UTF_8)
    val boundedBytes =
      if (rawBytes.size > MAX_CRASH_LOG_BYTES) {
        rawBytes.copyOf(MAX_CRASH_LOG_BYTES)
      } else {
        rawBytes
      }
    gateway.writeBytes(LAST_CRASH_FILE_NAME, boundedBytes)
  }

  suspend fun readLastCrashLog(): String? =
    withContext(ioDispatcher) {
      val bytes = gateway.readBytes(LAST_CRASH_FILE_NAME) ?: return@withContext null
      if (bytes.isEmpty()) return@withContext null
      bytes.toString(Charsets.UTF_8).trimEnd().takeIf { it.isNotEmpty() }
    }

  suspend fun clearCrashLog() {
    withContext(ioDispatcher) {
      gateway.delete(LAST_CRASH_FILE_NAME)
    }
  }

  suspend fun buildReport(
    appVersionLabel: String,
    androidOsLabel: String,
    deviceLabel: String,
    abiSummary: String,
    runtimeSummary: DiagnosticRuntimeSummary,
  ): String {
    val crashLog = readLastCrashLog()
    val crumbs = recentBreadcrumbs()
    return buildString(4096) {
      appendLine("=== DROIDAMP OFFLINE DIAGNOSTIC REPORT ===")
      appendLine("GeneratedUtc: ${formatIsoUtc(nowMsProvider())}")
      appendLine("AppVersion: $appVersionLabel")
      appendLine("Android: $androidOsLabel")
      appendLine("Device: $deviceLabel")
      appendLine("ABIs: $abiSummary")
      appendLine("StorageBackend: ${runtimeSummary.storageBackend}")
      appendLine("ActiveSkin: ${runtimeSummary.activeSkinName} (${runtimeSummary.activeSkinId})")
      appendLine("Playback: ${runtimeSummary.playbackStatus} · queue=${runtimeSummary.queueSize}")
      appendLine("AudioDsp: ${runtimeSummary.dspSummary}")
      appendLine()
      appendLine("--- Recent Breadcrumbs (${crumbs.size}) ---")
      if (crumbs.isEmpty()) {
        appendLine("(none recorded)")
      } else {
        crumbs.forEach(::appendLine)
      }
      appendLine()
      appendLine("--- Last Crash Log ---")
      if (crashLog == null) {
        appendLine("None recorded.")
      } else {
        appendLine(crashLog)
      }
    }
  }

  companion object {
    const val DIAGNOSTICS_DIR_NAME = "diagnostics"
    const val LAST_CRASH_FILE_NAME = "last_crash.log"
    const val MAX_BREADCRUMBS = 40
    const val MAX_CRASH_LOG_BYTES = 32 * 1024

    private fun sanitizeLine(
      raw: String,
      maxLen: Int,
    ): String =
      raw
        .replace('\r', ' ')
        .replace('\n', ' ')
        .trim()
        .take(maxLen)

    private fun formatIsoUtc(epochMs: Long): String {
      val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
      sdf.timeZone = TimeZone.getTimeZone("UTC")
      return sdf.format(Date(epochMs.coerceAtLeast(0L)))
    }
  }
}

object DroidAmpDiagnostics {
  @Volatile
  private var store: DiagnosticsLogStore? = null

  @Volatile
  private var handlerInstalled = false

  fun install(context: Context) {
    val activeStore = ensureStore(context)
    synchronized(this) {
      if (handlerInstalled) return
      val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
      Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        runCatching {
          activeStore.recordUncaughtCrashSync(thread.name, throwable)
        }
        previousHandler?.uncaughtException(thread, throwable)
      }
      handlerInstalled = true
    }
  }

  fun recordBreadcrumb(
    category: String,
    message: String,
  ) {
    store?.recordBreadcrumb(category, message)
  }

  suspend fun readLastCrashLog(context: Context): String? =
    ensureStore(context).readLastCrashLog()

  suspend fun clearLastCrashLog(context: Context) {
    ensureStore(context).clearCrashLog()
  }

  suspend fun buildDiagnosticReport(
    context: Context,
    runtimeSummary: DiagnosticRuntimeSummary,
  ): String {
    val appCtx = context.applicationContext
    val versionLabel =
      runCatching {
        val pkgInfo =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.packageManager.getPackageInfo(
              appCtx.packageName,
              PackageManager.PackageInfoFlags.of(0L),
            )
          } else {
            @Suppress("DEPRECATION")
            appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
          }
        val code = PackageInfoCompat.getLongVersionCode(pkgInfo)
        val name = pkgInfo.versionName ?: "unknown"
        "v$name ($code)"
      }.getOrDefault("unknown")

    return ensureStore(appCtx).buildReport(
      appVersionLabel = versionLabel,
      androidOsLabel = "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
      deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}",
      abiSummary = Build.SUPPORTED_ABIS.joinToString(", ").ifEmpty { "unknown" },
      runtimeSummary = runtimeSummary,
    )
  }

  private fun ensureStore(context: Context): DiagnosticsLogStore {
    val existing = store
    if (existing != null) return existing
    return synchronized(this) {
      store ?: DiagnosticsLogStore(
        gateway =
          FileByteStoreGateway {
            File(context.applicationContext.filesDir, DiagnosticsLogStore.DIAGNOSTICS_DIR_NAME)
          },
      ).also { store = it }
    }
  }
}
