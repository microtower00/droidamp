package com.droidamp.player.diagnostics

import com.droidamp.player.interop.ByteStoreGateway
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DroidAmpDiagnosticsTest {

  private class InMemoryGateway : ByteStoreGateway {
    val files = LinkedHashMap<String, ByteArray>()

    override fun readBytes(fileName: String): ByteArray? = files[fileName]

    override fun writeBytes(fileName: String, bytes: ByteArray) {
      files[fileName] = bytes.copyOf()
    }

    override fun delete(fileName: String) {
      files.remove(fileName)
    }
  }

  @Test
  fun ringBufferCapsBreadcrumbsAndBoundsCrashLogSize() = runTest {
    val gw = InMemoryGateway()
    var nowMs = 1_000L
    val store =
      DiagnosticsLogStore(
        gateway = gw,
        ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        nowMsProvider = { nowMs++ },
      )

    repeat(55) { i ->
      store.recordBreadcrumb("UI", "Event #$i\nline")
    }
    val crumbs = store.recentBreadcrumbs()
    assertEquals(DiagnosticsLogStore.MAX_BREADCRUMBS, crumbs.size)
    assertFalse(crumbs.first().contains("Event #0"))
    assertTrue(crumbs.last().contains("Event #54 line"))

    val hugeMessage = "X".repeat(64 * 1024)
    store.recordUncaughtCrashSync("main", IllegalStateException(hugeMessage))

    val rawBytes = gw.files[DiagnosticsLogStore.LAST_CRASH_FILE_NAME]
    assertNotNull(rawBytes)
    assertTrue(rawBytes!!.size <= DiagnosticsLogStore.MAX_CRASH_LOG_BYTES)

    val crashText = store.readLastCrashLog()
    assertNotNull(crashText)
    assertTrue(crashText!!.contains("IllegalStateException"))
    assertTrue(crashText.contains("Event #54 line"))

    val report =
      store.buildReport(
        appVersionLabel = "v0.2.0 (4)",
        androidOsLabel = "Android 15 (SDK 35)",
        deviceLabel = "Google Pixel",
        abiSummary = "arm64-v8a",
        runtimeSummary =
          DiagnosticRuntimeSummary(
            storageBackend = "SAF",
            activeSkinId = "droidamp-classic",
            activeSkinName = "DroidAmp Classic",
            playbackStatus = "PAUSED",
            queueSize = 12,
            dspSummary = "EQ=ON PEQ=OFF RG=TRACK",
          ),
      )
    assertTrue(report.contains("v0.2.0 (4)"))
    assertTrue(report.contains("DroidAmp Classic"))
    assertTrue(report.contains("IllegalStateException"))

    store.clearCrashLog()
    assertNull(store.readLastCrashLog())
  }
}
