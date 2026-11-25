package com.droidamp.player.audio.audiophile

import com.droidamp.player.audio.dsp.BiquadFilterType
import com.droidamp.player.interop.FileByteStoreGateway
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class ParametricEqStoreTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  private lateinit var prevLocale: Locale

  @Before
  fun setUp() {
    prevLocale = Locale.getDefault()
  }

  @After
  fun tearDown() {
    Locale.setDefault(prevLocale)
  }

  @Test
  fun roundTripProfilesStateAndDeviceBindings_survivesReloadUnderCommaLocale() = runTest {
    Locale.setDefault(Locale.ITALY)
    val dir = tempFolder.newFolder("audiophile_store")
    val store1 = ParametricEqStore(FileByteStoreGateway(dir))
    store1.ensureLoaded()

    val hd650 =
      PeqProfile(
        id = "peq_hd650",
        name = "Sennheiser\tHD650",
        preampDb = -6.5f,
        bands = listOf(
          PeqBand(true, BiquadFilterType.LOW_SHELF, 105.0, 5.5f, 0.71),
          PeqBand(true, BiquadFilterType.HIGH_SHELF, 7500.0, 2.25f, 0.71),
        ),
      )
    store1.saveProfile(hd650)
    store1.saveActiveState(
      ParametricEqState(
        enabled = true,
        activeProfileId = "peq_hd650",
        preampDb = -6.5f,
        bands = hd650.bands,
      ),
    )
    store1.saveDeviceBinding(
      DeviceAudioBinding(
        deviceKey = "usb_dac:qudelix_5k",
        deviceDisplayName = "Qudelix-5K USB",
        peqProfileId = "peq_hd650",
        bs2bPresetName = "SUBTLE",
      ),
    )

    val store2 = ParametricEqStore(FileByteStoreGateway(dir))
    store2.ensureLoaded()
    assertEquals(1, store2.profiles.value.size)
    assertEquals(hd650.name, store2.profiles.value.first().name)
    assertEquals(2, store2.profiles.value.first().bands.size)
    assertTrue(store2.activeState.value.enabled)
    assertEquals(-6.5f, store2.activeState.value.preampDb, 0.001f)
    assertEquals(1, store2.deviceBindings.value.size)
    assertEquals("peq_hd650", store2.deviceBindings.value.first().peqProfileId)

    // Deleting profile clears stale reference or keeps BS2B-only binding cleanly
    assertTrue(store2.deleteProfile("peq_hd650"))
    assertTrue(store2.profiles.value.isEmpty())
    assertEquals(null, store2.deviceBindings.value.first().peqProfileId)
    assertEquals("SUBTLE", store2.deviceBindings.value.first().bs2bPresetName)
  }
}
