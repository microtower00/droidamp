package com.droidamp.player.perf

import android.graphics.Bitmap
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.droidamp.player.KeepScreenOnRoot
import com.droidamp.player.MainActivity
import com.droidamp.player.audio.audiophile.LoudnessMetadataCache
import com.droidamp.player.audio.audiophile.LoudnessScanCoordinator
import com.droidamp.player.audio.audiophile.LoudnessScanOutcome
import com.droidamp.player.audio.audiophile.ParametricEqStore
import com.droidamp.player.audio.audiophile.PcmTrackLoudnessScanner
import com.droidamp.player.audio.service.AudioEngineGateway
import com.droidamp.player.audio.service.DspPreferencesStore
import com.droidamp.player.audio.service.Media3AudioEngineController
import com.droidamp.player.domain.model.AudioTrack
import com.droidamp.player.domain.model.ChannelMode
import com.droidamp.player.domain.model.ClassicWinampPresets
import com.droidamp.player.domain.model.FolderEntry
import com.droidamp.player.domain.model.PlaybackStatus
import com.droidamp.player.domain.model.StorageBackend
import com.droidamp.player.e2e.harness.DroidAmpSelectors
import com.droidamp.player.interop.BinaryEqfCodec
import com.droidamp.player.interop.FileByteStoreGateway
import com.droidamp.player.interop.UserEqPresetStore
import com.droidamp.player.skin.AndroidSkinRepository
import com.droidamp.player.skin.ClassicDroidAmpSkin
import com.droidamp.player.skin.DroidAmpSkin
import com.droidamp.player.skin.InMemorySkinPreferencesStore
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.skin.SkinRenderMode
import com.droidamp.player.skin.SkinStorageGateway
import com.droidamp.player.skin.StoredSkinFile
import com.droidamp.player.skin.wsz.AndroidSkinBitmapDecoder
import com.droidamp.player.skin.wsz.DecodedSkinBitmap
import com.droidamp.player.skin.wsz.SkinBitmapDecoder
import com.droidamp.player.skin.wsz.SpriteRect
import com.droidamp.player.skin.wsz.WszSkinLoader
import com.droidamp.player.storage.AppPreferences
import com.droidamp.player.storage.AudioMetadataExtractor
import com.droidamp.player.storage.AudioMetadataProbe
import com.droidamp.player.storage.CachedLibrarySnapshot
import com.droidamp.player.storage.FileLibraryCacheStorage
import com.droidamp.player.storage.InMemoryAppPreferencesRepository
import com.droidamp.player.storage.KeepScreenOnMode
import com.droidamp.player.storage.LibraryMetadataCache
import com.droidamp.player.storage.MediaStoreAudioRecord
import com.droidamp.player.storage.MediaStoreGateway
import com.droidamp.player.storage.MediaStoreMusicSourceRepository
import com.droidamp.player.storage.MediaStorePlaylistFileRecord
import com.droidamp.player.storage.MediaStorePlaylistRecord
import com.droidamp.player.storage.ProbedAudioMetadata
import com.droidamp.player.storage.SafDocumentNode
import com.droidamp.player.storage.SafMusicSourceRepository
import com.droidamp.player.storage.SafTreeGateway
import com.droidamp.player.storage.StoragePreferencesStore
import com.droidamp.player.storage.SwitchingMusicSourceRepository
import com.droidamp.player.ui.components.LocalRecompositionObserver
import com.droidamp.player.ui.rack.DroidAmpRackScreen
import com.droidamp.player.ui.rack.DroidAmpViewModel
import com.droidamp.player.ui.rack.FakeAudioEngineController
import com.droidamp.player.ui.rack.FakeMusicSourceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class EmulatorPerformanceGateTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun strictModeZeroMainThreadDiskIoOnColdStart() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return

    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val appContext = instrumentation.targetContext
    val coldStartDir = File(appContext.cacheDir, "strictmode_coldstart_${System.nanoTime()}").apply { mkdirs() }
    val libCacheDir = File(coldStartDir, "library_cache").apply { mkdirs() }
    val eqDir = File(coldStartDir, "eq").apply { mkdirs() }
    val audioDir = File(coldStartDir, "audiophile").apply { mkdirs() }

    // Seed app files directory AND isolated coldstart directory with realistic caches/presets
    seedColdStartFiles(
      libraryCacheDir = File(appContext.filesDir, "library_cache").apply { mkdirs() },
      eqDir = File(appContext.filesDir, "eq").apply { mkdirs() },
      peqDir = File(appContext.filesDir, "audiophile").apply { mkdirs() },
    )
    seedColdStartFiles(libraryCacheDir = libCacheDir, eqDir = eqDir, peqDir = audioDir)

    val appViolations = Collections.synchronizedList(ArrayList<String>())
    val executor = Executors.newSingleThreadExecutor()
    var previousPolicy: StrictMode.ThreadPolicy? = null

    val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val mainInitScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    try {
      instrumentation.runOnMainSync {
        previousPolicy = StrictMode.getThreadPolicy()
        val policy = StrictMode.ThreadPolicy.Builder()
          .detectDiskReads()
          .detectDiskWrites()
          .penaltyListener(executor) { violation ->
            val stack = violation.stackTrace
            val hasAppFrame = stack.any { frame ->
              frame.className.startsWith("com.droidamp.player.") &&
                !frame.className.startsWith("com.droidamp.player.perf.")
            }
            if (hasAppFrame) {
              val summary = buildString {
                append(violation.javaClass.simpleName).append(": ").append(violation.message).append('\n')
                stack.filter { it.className.startsWith("com.droidamp.player.") }.take(6).forEach {
                  append("  at ").append(it).append('\n')
                }
              }
              appViolations.add(summary)
            }
          }
          .build()
        StrictMode.setThreadPolicy(policy)
      }

      // 1) Launch real MainActivity on Main under active StrictMode
      ActivityScenario.launch(MainActivity::class.java).use {
        Thread.sleep(600L)
      }

      // 2) Deterministically construct full cold-start dependency chain on Main thread under StrictMode
      // (guarantees cold-start cache/preset paths are covered even if AppContainer singleton already existed)
      instrumentation.runOnMainSync {
        val storageDs = PreferenceDataStoreFactory.create(
          corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
          scope = dataScope,
          produceFile = { File(coldStartDir, "storage.preferences_pb") },
        )
        val dspDs = PreferenceDataStoreFactory.create(
          corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
          scope = dataScope,
          produceFile = { File(coldStartDir, "dsp.preferences_pb") },
        )
        val storagePrefs = StoragePreferencesStore(storageDs)
        val dspPrefs = DspPreferencesStore(dspDs)
        val libCache = LibraryMetadataCache(FileLibraryCacheStorage(libCacheDir))
        val extractor = AudioMetadataExtractor(
          probe = object : AudioMetadataProbe {
            override fun probe(uriString: String): ProbedAudioMetadata? = null
          },
        )
        val safGateway = object : SafTreeGateway {
          override fun takePersistablePermission(treeUriString: String): Boolean = false
          override fun releasePersistablePermission(treeUriString: String) {}
          override fun getPersistedReadTreeUris(): Set<String> = emptySet()
          override fun isTreeAccessible(treeUriString: String): Boolean = false
          override fun getTreeRootNode(treeUriString: String): SafDocumentNode? = null
          override fun listChildren(treeUriString: String, directoryUriString: String): List<SafDocumentNode>? = null
          override fun readTextFile(documentUriString: String): String? = null
          override fun writeTextFile(
            treeUriString: String,
            directoryUriString: String,
            fileName: String,
            mimeType: String,
            content: String,
          ): SafDocumentNode? = null
        }
        val msGateway = object : MediaStoreGateway {
          override fun hasAudioReadPermission(): Boolean = false
          override fun queryAudioTracks(): List<MediaStoreAudioRecord> = emptyList()
          override fun queryPlaylists(): List<MediaStorePlaylistRecord> = emptyList()
          override fun queryPlaylistFiles(): List<MediaStorePlaylistFileRecord> = emptyList()
          override fun readTextFile(uriOrPath: String): String? = null
          override fun writeM3u8PlaylistFile(fileName: String, content: String): MediaStorePlaylistFileRecord? = null
        }

        val safRepo = SafMusicSourceRepository(safGateway, storagePrefs, extractor, scope = mainInitScope)
        val msRepo = MediaStoreMusicSourceRepository(msGateway, extractor)
        val musicRepo = SwitchingMusicSourceRepository(
          safRepository = safRepo,
          mediaStoreRepository = msRepo,
          preferencesStore = storagePrefs,
          scope = mainInitScope,
          metadataCache = libCache,
        )
        val loudnessCache = LoudnessMetadataCache(FileLibraryCacheStorage(libCacheDir))
        val coordinator = LoudnessScanCoordinator(
          scope = mainInitScope,
          scanner = object : PcmTrackLoudnessScanner {
            override suspend fun scanTrack(track: AudioTrack): LoudnessScanOutcome =
              LoudnessScanOutcome.Failed("unused")
          },
          cache = loudnessCache,
        )
        val userEqStore = UserEqPresetStore(FileByteStoreGateway(eqDir))
        val peqStore = ParametricEqStore(FileByteStoreGateway(audioDir))
        val noopGateway = object : AudioEngineGateway {
          override fun setListener(listener: AudioEngineGateway.Listener?) {}
          override fun setQueue(tracks: List<AudioTrack>, startIndex: Int, playWhenReady: Boolean) {}
          override fun syncQueueWithoutInterrupting(tracks: List<AudioTrack>, currentIndex: Int) {}
          override fun selectTrackAt(index: Int, playWhenReady: Boolean) {}
          override fun play() {}
          override fun pause() {}
          override fun stop() {}
          override fun seekTo(positionMs: Long) {}
          override fun setRepeatMode(mode: com.droidamp.player.domain.model.RepeatMode) {}
          override fun setShuffleEnabled(enabled: Boolean) {}
          override fun applyDspSettings(settings: com.droidamp.player.domain.model.DspSettings) {}
          override fun applyEqualizerState(state: com.droidamp.player.domain.model.EqualizerState) {}
          override fun applyVolume(volume0To255: Int) {}
          override fun applyBalance(balanceMinus127To127: Int) {}
          override fun applyReplayGainMetadata(metadata: com.droidamp.player.audio.dsp.ReplayGainMetadata) {}
          override fun readVisualizerFrame(isPlaying: Boolean) =
            com.droidamp.player.domain.model.VisualizerFrame.SILENT
          override fun resetVisualizer() {}
          override fun currentPositionMs(): Long = 0L
          override fun currentDurationMs(): Long = 0L
          override fun onCrossfadeProgressTick(
            isPlaying: Boolean,
            positionMs: Long,
            durationMs: Long,
            currentTrack: AudioTrack?,
            nextCandidate: com.droidamp.player.audio.service.CrossfadeController.NextTrackCandidate?,
          ) {}
          override fun cancelCrossfade() {}
        }
        val engine = Media3AudioEngineController(noopGateway, dspPrefs, mainInitScope)
        val vm = DroidAmpViewModel(
          audioEngine = engine,
          musicRepository = musicRepo,
          userEqPresetStore = userEqStore,
          parametricEqStore = peqStore,
          loudnessScanCoordinator = coordinator,
        )
        // Consume VM so initialization cannot be dead-eliminated
        Log.i(TAG, "strictMode vm scan cached=${vm.loudnessScanProgress.value.cachedTrackCount}")
      }

      Thread.sleep(1_200L)
    } finally {
      mainInitScope.cancel()
      dataScope.cancel()
      instrumentation.runOnMainSync {
        previousPolicy?.let { StrictMode.setThreadPolicy(it) }
      }
      executor.shutdown()
      coldStartDir.deleteRecursively()
    }

    Log.i(TAG, "[PERF_GATE] strictmode_app_disk_io_violations=${appViolations.size}")
    appViolations.forEachIndexed { idx, detail ->
      Log.w(TAG, "[PERF_GATE] violation[$idx]:\n$detail")
    }
    assertTrue(
      "Expected 0 app main-thread StrictMode disk I/O violations on cold start, got ${appViolations.size}:\n" +
        appViolations.take(4).joinToString("\n---\n"),
      appViolations.isEmpty(),
    )
  }

  @Test
  fun composeRecompositionBudgetDuringPlaybackAndPan() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val engine = FakeAudioEngineController(scope = scope, enableSimulationTicker = false)
    val repository = FakeMusicSourceRepository(startLinked = true)
    val prefsRepo = InMemoryAppPreferencesRepository(
      AppPreferences(keepScreenOnMode = KeepScreenOnMode.WHILE_PLAYING),
    )
    val tracks = (0 until 50).map { i ->
      AudioTrack(
        id = "rk-$i",
        uriString = "file:///music/t_$i.flac",
        title = "Track $i",
        artist = "Artist",
        album = "Album",
        fileName = "t_$i.flac",
        folderPath = "/Music",
        durationMs = 240_000L,
        sampleRateHz = 44_100,
      )
    }
    runBlocking {
      engine.replaceQueue(tracks, startIndex = 0, autoPlay = true)
    }
    val viewModel = DroidAmpViewModel(
      audioEngine = engine,
      musicRepository = repository,
      appPreferencesRepository = prefsRepo,
    )

    val counts = ConcurrentHashMap<String, AtomicInteger>()
    val observer: (String) -> Unit = { tag ->
      counts.getOrPut(tag) { AtomicInteger(0) }.incrementAndGet()
    }

    try {
      composeTestRule.setContent {
        CompositionLocalProvider(
          LocalDroidAmpSkin provides ClassicDroidAmpSkin,
          LocalRecompositionObserver provides observer,
        ) {
          KeepScreenOnRoot(
            appPreferencesFlow = viewModel.appPreferences,
            playbackStateFlow = viewModel.playbackState,
            onKeepScreenOnChanged = {},
          ) {
            DroidAmpRackScreen(viewModel = viewModel)
          }
        }
      }
      composeTestRule.waitForIdle()
      // Allow initial hydration / library fetch to settle before resetting counters
      composeTestRule.mainClock.advanceTimeBy(300L)
      composeTestRule.waitForIdle()

      counts.values.forEach { it.set(0) }

      // 1) Simulate 30 playback position + visualizer updates while PLAYING
      repeat(30) { step ->
        engine.seekTo(2_000L + step * 100L)
        composeTestRule.mainClock.advanceTimeBy(40L)
        composeTestRule.waitForIdle()
      }

      val rootOnTicks = counts["main_root"]?.get() ?: 0
      val rackOnTicks = counts["rack_screen"]?.get() ?: 0
      val sheetOnTicks = counts["sheet_panel"]?.get() ?: 0
      Log.w(
        TAG,
        "[PERF_GATE] recompositions_root_on_30_ticks=$rootOnTicks " +
          "recompositions_rack_on_30_ticks=$rackOnTicks " +
          "recompositions_sheet_on_30_ticks=$sheetOnTicks",
      )

      // 2) Smooth multi-step drawer pan while playback ticker runs
      counts.values.forEach { it.set(0) }
      val titleBounds =
        composeTestRule
          .onNode(
            (hasText("DROIDAMP QUEUE (", substring = true) and hasText("▲", substring = true)) or
              hasText("DROIDAMP LIBRARY", substring = true) or
              hasText("DROIDAMP PLAYLIST", substring = true),
            useUnmergedTree = true,
          )
          .fetchSemanticsNode()
          .boundsInRoot
      val dragDistPx = with(composeTestRule.density) { 180.dp.toPx() }
      composeTestRule.onRoot().performTouchInput {
        down(titleBounds.center)
        val steps = 8
        for (s in 1..steps) {
          moveBy(Offset(0f, -dragDistPx / steps))
        }
        up()
      }
      composeTestRule.waitForIdle()

      val rootOnPan = counts["main_root"]?.get() ?: 0
      val rackOnPan = counts["rack_screen"]?.get() ?: 0
      val sheetOnPan = counts["sheet_panel"]?.get() ?: 0
      Log.w(
        TAG,
        "[PERF_GATE] recompositions_on_pan root=$rootOnPan rack=$rackOnPan sheet=$sheetOnPan",
      )

      assertTrue(
        "Recomposition gate failed: rootOnTicks=$rootOnTicks rackOnTicks=$rackOnTicks " +
          "sheetOnTicks=$sheetOnTicks rackOnPan=$rackOnPan rootOnPan=$rootOnPan sheetOnPan=$sheetOnPan",
        rootOnTicks == 0 && rackOnTicks == 0 && sheetOnTicks == 0 && rackOnPan <= 3,
      )
    } finally {
      scope.cancel()
    }
  }

  @Test
  fun skinBoundedLruCacheAndTempBitmapRecycling() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val amberBytes = context.assets.open("skins/amber_hifi_rack.wsz").use { it.readBytes() }
    val cyberBytes = context.assets.open("skins/cyber_ice_99.wsz").use { it.readBytes() }
    val legacyBmpWszBytes = buildMinimalLegacyWszBytes()

    val skinFiles = listOf(
      "skin_one.wsz" to amberBytes,
      "skin_two.wsz" to cyberBytes,
      "skin_three.wsz" to amberBytes,
      "skin_four.wsz" to cyberBytes,
      "skin_legacy.wsz" to legacyBmpWszBytes,
    )

    val gateway = object : SkinStorageGateway {
      override fun listBundledShowcaseSkins(): List<String> = emptyList()
      override fun readBundledShowcaseSkin(fileName: String): ByteArray? = null
      override fun listImportedSkins(): List<StoredSkinFile> =
        skinFiles.map { (name, _) -> StoredSkinFile(name, "/virtual/$name") }
      override fun readImportedSkin(fileName: String): ByteArray? =
        skinFiles.firstOrNull { it.first == fileName }?.second
      override fun writeImportedSkin(fileName: String, bytes: ByteArray): StoredSkinFile =
        StoredSkinFile(fileName, "/virtual/$fileName")
      override fun deleteImportedSkin(fileName: String): Boolean = false
      override fun listSafSkins(rootUriString: String): List<StoredSkinFile> = emptyList()
      override fun readExternalUriBytes(uriString: String): ByteArray? = null
      override fun resolveExternalDisplayName(uriString: String): String? = null
    }

    val decodedBitmaps = Collections.synchronizedList(ArrayList<Bitmap>())
    val realDecoder = AndroidSkinBitmapDecoder()
    val trackingDecoder = object : SkinBitmapDecoder {
      override fun decode(bytes: ByteArray): DecodedSkinBitmap? {
        val inner = realDecoder.decode(bytes) ?: return null
        val underlyingBitmap = runCatching {
          inner.javaClass.getDeclaredField("bitmap").apply { isAccessible = true }.get(inner) as? Bitmap
        }.getOrNull()
        if (underlyingBitmap != null) {
          decodedBitmaps.add(underlyingBitmap)
        }
        return inner
      }

      override fun cropToImageBitmap(bitmap: DecodedSkinBitmap, rect: SpriteRect) =
        realDecoder.cropToImageBitmap(bitmap, rect)

      override fun decodeFullImageBitmap(bytes: ByteArray) = realDecoder.decodeFullImageBitmap(bytes)

      override fun assembleHorizontalStrip(bitmap: DecodedSkinBitmap, rects: List<SpriteRect>) =
        realDecoder.assembleHorizontalStrip(bitmap, rects)
    }

    val loader = WszSkinLoader(trackingDecoder)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      val repo = AndroidSkinRepository(
        storageGateway = gateway,
        preferencesStore = InMemorySkinPreferencesStore(),
        scope = scope,
        loader = loader,
        ioDispatcher = Dispatchers.Default,
      )

      // Wait until initial scan populates all 5 skins + built-in classic
      val deadlineMs = System.currentTimeMillis() + 10_000L
      while (repo.availableSkins.value.size < 6 && System.currentTimeMillis() < deadlineMs) {
        Thread.sleep(20L)
      }
      assertTrue("Expected 6 available skins, got ${repo.availableSkins.value.size}", repo.availableSkins.value.size == 6)

      for ((name, _) in skinFiles) {
        val targetId = "imported:$name"
        repo.selectSkin(targetId)
        val loadDeadline = System.currentTimeMillis() + 5_000L
        while (repo.activeSkin.value.id != targetId && System.currentTimeMillis() < loadDeadline) {
          Thread.sleep(15L)
        }
      }

      // Exercise CLASSIC_RAW_BMP full sheet decoding & slicing + identity-crop guard
      decodedBitmaps.clear()
      val loadedLegacy = loader.load(
        id = "imported:legacy_raw",
        displayName = "Legacy Raw",
        zipBytes = legacyBmpWszBytes,
        legacyRenderMode = SkinRenderMode.CLASSIC_RAW_BMP,
      )
      val totalDecoded = decodedBitmaps.size
      val recycledCount = decodedBitmaps.count { it.isRecycled }
      val unrecycled = totalDecoded - recycledCount

      // Every retained sprite ImageBitmap must remain valid (not recycled!)
      val playSprite = loadedLegacy.sprites.transportNormal.values.firstOrNull()
        ?: error("Expected cropped transport sprite in legacy skin")
      assertTrue("Retained sprite bitmap must not be recycled", !playSprite.asAndroidBitmap().isRecycled)

      val cacheSize = readDecodedCacheSize(repo)
      Log.w(
        TAG,
        "[PERF_GATE] skin_decoded_cache_size=$cacheSize " +
          "temp_bmps_decoded=$totalDecoded temp_bmps_recycled=$recycledCount unrecycled=$unrecycled",
      )

      assertTrue(
        "Skin gate failed: cacheSize=$cacheSize (expected <= 3), " +
          "tempDecoded=$totalDecoded tempRecycled=$recycledCount unrecycled=$unrecycled (expected 0)",
        cacheSize in 1..3 && unrecycled == 0,
      )
    } finally {
      scope.cancel()
    }
  }

  private fun readDecodedCacheSize(repo: AndroidSkinRepository): Int {
    val directMethod = runCatching {
      repo.javaClass.getDeclaredMethod("decodedCacheSize\$app_debug").apply { isAccessible = true }
    }.getOrNull() ?: runCatching {
      repo.javaClass.getDeclaredMethod("decodedCacheSize").apply { isAccessible = true }
    }.getOrNull()
    if (directMethod != null) {
      return directMethod.invoke(repo) as Int
    }
    val field = repo.javaClass.getDeclaredField("decodedCache").apply { isAccessible = true }
    val map = field.get(repo) as Map<*, *>
    return map.size
  }

  private fun seedColdStartFiles(
    libraryCacheDir: File,
    eqDir: File,
    peqDir: File,
  ) {
    val libCache = LibraryMetadataCache(FileLibraryCacheStorage(libraryCacheDir))
    val tracks = (0 until 500).map { i ->
      AudioTrack(
        id = "seed-$i",
        uriString = "content://tree/music/t_$i.flac",
        title = "Seed Track $i",
        artist = "Artist",
        album = "Album",
        fileName = "t_$i.flac",
        folderPath = "Music",
        durationMs = 180_000L,
        bitrateKbps = 900,
        sampleRateHz = 44_100,
        channelMode = ChannelMode.STEREO,
      )
    }
    libCache.save(
      CachedLibrarySnapshot(
        backend = StorageBackend.SAF,
        roots = listOf(FolderEntry("content://tree/music", "Music", listOf("Music"), 500, 0)),
        tracks = tracks,
        updatedAtEpochMs = 1_700_000_000L,
      ),
    )

    val lCache = LoudnessMetadataCache(FileLibraryCacheStorage(libraryCacheDir))
    lCache.ensureLoaded()
    val entries = (0 until 100).map { i ->
      com.droidamp.player.audio.audiophile.CachedLoudnessEntry(
        uriString = "content://tree/music/t_$i.flac",
        durationMs = 180_000L,
        trackGainDb = -4.2f,
        trackPeak = 0.92f,
        integratedLufs = -13.8,
      )
    }
    lCache.putAll(entries)

    val q1Bytes = BinaryEqfCodec().encodePresetLibraryQ1(listOf(ClassicWinampPresets.ROCK, ClassicWinampPresets.TECHNO))
    FileByteStoreGateway(eqDir).writeBytes(UserEqPresetStore.PRESETS_Q1_FILE, q1Bytes)

    FileByteStoreGateway(peqDir).writeBytes(
      "peq_state.tsv",
      "PEQ_STATE\t1\nSTATE\ttrue\tpeq_ref\t-3.0000\nBAND\ttrue\tPEAKING\t1000.0000\t2.5000\t1.4000\n".toByteArray(Charsets.UTF_8),
    )
  }

  private fun buildMinimalLegacyWszBytes(): ByteArray {
    // Dimensions large enough for WszSpriteCoordinates + WszPaletteExtractor
    val bmp275x116 = createSolidBmp24(275, 116, 0x262D3B)
    val bmp344x72 = createSolidBmp24(344, 72, 0x1E2430)
    val bmp136x36 = createSolidBmp24(136, 36, 0x182028)
    val bmp275x315 = createSolidBmp24(275, 315, 0x202736)
    val bmp68x433 = createSolidBmp24(68, 433, 0x2A3240)
    val bmp280x186 = createSolidBmp24(280, 186, 0x1B222D)
    val out = ByteArrayOutputStream(32 * 1024)
    ZipOutputStream(out).use { zos ->
      val sheets = mapOf(
        "main.bmp" to bmp275x116,
        "titlebar.bmp" to bmp344x72,
        "cbuttons.bmp" to bmp136x36,
        "nums_ex.bmp" to createSolidBmp24(120, 20, 0x050C08),
        "playpaus.bmp" to createSolidBmp24(42, 18, 0x00FF66),
        "shufrep.bmp" to bmp136x36,
        "monoster.bmp" to createSolidBmp24(56, 24, 0x00FF66),
        "volume.bmp" to bmp68x433,
        "balance.bmp" to bmp68x433,
        "posbar.bmp" to createSolidBmp24(278, 20, 0x334055),
        "eqmain.bmp" to bmp275x315,
        "pledit.bmp" to bmp280x186,
        "viscolor.txt" to "0,10,6\n0,40,24\n0,255,102\n".toByteArray(),
        "pledit.txt" to "[Text]\nNormal=#00FF66\nCurrent=#FFFFFF\nNormalBG=#050C08\nSelectedBG=#143326\n".toByteArray(),
      )
      for ((name, data) in sheets) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(data)
        zos.closeEntry()
      }
    }
    return out.toByteArray()
  }

  private fun createSolidBmp24(width: Int, height: Int, rgb24: Int): ByteArray {
    val rowStride = (width * 3 + 3) and -4
    val pixelBytes = rowStride * height
    val fileSize = 54 + pixelBytes
    val buf = ByteBuffer.allocate(fileSize).order(ByteOrder.LITTLE_ENDIAN)
    buf.put('B'.code.toByte())
    buf.put('M'.code.toByte())
    buf.putInt(fileSize)
    buf.putShort(0)
    buf.putShort(0)
    buf.putInt(54)
    buf.putInt(40)
    buf.putInt(width)
    buf.putInt(height)
    buf.putShort(1)
    buf.putShort(24)
    buf.putInt(0)
    buf.putInt(pixelBytes)
    buf.putInt(2835)
    buf.putInt(2835)
    buf.putInt(0)
    buf.putInt(0)
    val b = (rgb24 and 0xFF).toByte()
    val g = ((rgb24 ushr 8) and 0xFF).toByte()
    val r = ((rgb24 ushr 16) and 0xFF).toByte()
    val arr = buf.array()
    for (y in 0 until height) {
      var off = 54 + y * rowStride
      for (x in 0 until width) {
        arr[off++] = b
        arr[off++] = g
        arr[off++] = r
      }
    }
    return arr
  }

  private companion object {
    const val TAG = "EmulatorPerfGate"
  }
}
