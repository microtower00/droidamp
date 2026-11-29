package com.droidamp.player.storage

import com.droidamp.player.domain.model.StorageBackend
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioDecoderCapabilityCheckerTest {

  @Test
  fun registry_allowsCoreFormats_andGatesExoticsOnPlatformMimeSupport() {
    val noExotics = emptySet<String>()
    for (coreExt in listOf("mp3", "flac", "ogg", "opus", "wav", "m4a", "aac", "alac", "aiff")) {
      assertTrue(
        "Core format $coreExt must always be supported",
        AudioCodecCapabilityRegistry.isExtensionSupportedByMimeSet(coreExt, noExotics),
      )
    }

    for (exotic in listOf("wv", "ape", "tta", "dsf", "dff", "wma", "spx")) {
      assertFalse(
        "Exotic format $exotic without OEM decoder must be rejected",
        AudioCodecCapabilityRegistry.isExtensionSupportedByMimeSet(exotic, noExotics),
      )
    }

    val wavpackOnly = setOf("audio/x-wavpack", "audio/flac")
    assertTrue(AudioCodecCapabilityRegistry.isExtensionSupportedByMimeSet("wv", wavpackOnly))
    assertFalse(AudioCodecCapabilityRegistry.isExtensionSupportedByMimeSet("ape", wavpackOnly))
    assertFalse(AudioCodecCapabilityRegistry.isExtensionSupportedByMimeSet("dsf", wavpackOnly))
  }

  @Test
  fun storageSupportedFormats_filtersOutUnsupportedExoticExtensionsViaChecker() {
    val strictChecker =
      AudioDecoderCapabilityChecker { ext ->
        AudioCodecCapabilityRegistry.isExtensionSupportedByMimeSet(ext, emptySet())
      }

    assertTrue(StorageSupportedFormats.isAudioFile("track.flac", "audio/flac", strictChecker))
    assertTrue(StorageSupportedFormats.isAudioFile("track.opus", "audio/opus", strictChecker))
    assertFalse(StorageSupportedFormats.isAudioFile("track.wv", "audio/x-wavpack", strictChecker))
    assertFalse(StorageSupportedFormats.isAudioFile("track.ape", "audio/x-ape", strictChecker))
    assertFalse(StorageSupportedFormats.isAudioFile("track.dsf", "audio/dsd", strictChecker))
    assertFalse(StorageSupportedFormats.isAudioFile("playlist.m3u8", "audio/x-mpegurl", strictChecker))
  }

  @Test
  fun mediaStoreRepository_excludesExoticFormatsRejectedByCapabilityChecker() = runTest {
    val strictChecker =
      AudioDecoderCapabilityChecker { ext ->
        AudioCodecCapabilityRegistry.isExtensionSupportedByMimeSet(ext, emptySet())
      }
    val gateway =
      object : MediaStoreGateway {
        override fun hasAudioReadPermission(): Boolean = true

        override fun queryAudioTracks(): List<MediaStoreAudioRecord> =
          listOf(
            MediaStoreAudioRecord(
              mediaId = 1L,
              contentUriString = "content://media/external/audio/media/1",
              displayName = "valid.flac",
              title = "Valid",
              artist = "Artist",
              album = "Album",
              durationMs = 120_000L,
              relativePath = "Music/",
              mimeType = "audio/flac",
            ),
            MediaStoreAudioRecord(
              mediaId = 2L,
              contentUriString = "content://media/external/audio/media/2",
              displayName = "exotic.ape",
              title = "Exotic",
              artist = "Artist",
              album = "Album",
              durationMs = 120_000L,
              relativePath = "Music/",
              mimeType = "audio/x-ape",
            ),
            MediaStoreAudioRecord(
              mediaId = 3L,
              contentUriString = "content://media/external/audio/media/3",
              displayName = "sacd.dsf",
              title = "SACD",
              artist = "Artist",
              album = "Album",
              durationMs = 120_000L,
              relativePath = "Music/",
              mimeType = "audio/dsd",
            ),
          )

        override fun queryPlaylists(): List<MediaStorePlaylistRecord> = emptyList()
        override fun queryPlaylistFiles(): List<MediaStorePlaylistFileRecord> = emptyList()
        override fun readTextFile(uriOrPath: String): String? = null
        override fun writeM3u8PlaylistFile(fileName: String, content: String): MediaStorePlaylistFileRecord? = null
      }

    val repo =
      MediaStoreMusicSourceRepository(
        gateway = gateway,
        metadataExtractor =
          AudioMetadataExtractor(
            probe =
              object : AudioMetadataProbe {
                override fun probe(uriString: String): ProbedAudioMetadata? = null
              },
          ),
        decoderCapabilityChecker = strictChecker,
      )

    assertEquals(StorageBackend.MEDIA_STORE, repo.storageBackend.value)
    val folder = repo.browseFolder(MediaStoreMusicSourceRepository.MEDIASTORE_ROOT_URI)
    val musicDir = folder.folders.first()
    val contents = repo.browseFolder(musicDir.uriString)
    assertEquals(listOf("valid.flac"), contents.tracks.map { it.fileName })
  }
}
