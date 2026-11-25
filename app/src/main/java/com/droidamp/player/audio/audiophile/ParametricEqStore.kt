package com.droidamp.player.audio.audiophile

import com.droidamp.player.audio.dsp.BiquadFilter
import com.droidamp.player.audio.dsp.BiquadFilterType
import com.droidamp.player.interop.ByteStoreGateway
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Pure-Kotlin Data/Text persistence for Parametric EQ profiles, active PEQ curve,
 * and per-output-device auto-profiles under `filesDir/audiophile/`.
 */
class ParametricEqStore(
  private val gateway: ByteStoreGateway,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val mutex = Mutex()
  private var loaded = false

  private val _profiles = MutableStateFlow<List<PeqProfile>>(emptyList())
  val profiles: StateFlow<List<PeqProfile>> = _profiles.asStateFlow()

  private val _activeState = MutableStateFlow(ParametricEqState())
  val activeState: StateFlow<ParametricEqState> = _activeState.asStateFlow()

  private val _deviceBindings = MutableStateFlow<List<DeviceAudioBinding>>(emptyList())
  val deviceBindings: StateFlow<List<DeviceAudioBinding>> = _deviceBindings.asStateFlow()

  suspend fun ensureLoaded() {
    mutex.withLock {
      ensureLoadedLocked()
    }
  }

  suspend fun saveProfile(profile: PeqProfile): PeqProfile =
    mutex.withLock {
      ensureLoadedLocked()
      val safe = profile.sanitized()
      val next =
        _profiles.value
          .filterNot { it.id == safe.id }
          .plus(safe)
          .sortedBy { it.name.lowercase(Locale.ROOT) }
      _profiles.value = next
      writeProfilesLocked(next)
      safe
    }

  suspend fun deleteProfile(profileId: String): Boolean =
    mutex.withLock {
      ensureLoadedLocked()
      val next = _profiles.value.filterNot { it.id == profileId }
      if (next.size == _profiles.value.size) return@withLock false
      _profiles.value = next
      writeProfilesLocked(next)
      val nextBindings = _deviceBindings.value.filterNot { it.peqProfileId == profileId && it.bs2bPresetName == null }
        .map { b -> if (b.peqProfileId == profileId) b.copy(peqProfileId = null) else b }
      if (nextBindings != _deviceBindings.value) {
        _deviceBindings.value = nextBindings
        writeBindingsLocked(nextBindings)
      }
      true
    }

  suspend fun saveActiveState(state: ParametricEqState): ParametricEqState =
    mutex.withLock {
      ensureLoadedLocked()
      val safe = state.sanitized()
      _activeState.value = safe
      writeStateLocked(safe)
      safe
    }

  suspend fun saveDeviceBinding(binding: DeviceAudioBinding) =
    mutex.withLock {
      ensureLoadedLocked()
      val cleanKey = binding.deviceKey.trim()
      if (cleanKey.isEmpty()) return@withLock
      val cleaned =
        binding.copy(
          deviceKey = cleanKey,
          deviceDisplayName = binding.deviceDisplayName.trim().ifEmpty { cleanKey },
        )
      val next =
        _deviceBindings.value
          .filterNot { it.deviceKey == cleanKey }
          .plus(cleaned)
          .sortedBy { it.deviceDisplayName.lowercase(Locale.ROOT) }
      _deviceBindings.value = next
      writeBindingsLocked(next)
    }

  suspend fun deleteDeviceBinding(deviceKey: String): Boolean =
    mutex.withLock {
      ensureLoadedLocked()
      val next = _deviceBindings.value.filterNot { it.deviceKey == deviceKey }
      if (next.size == _deviceBindings.value.size) return@withLock false
      _deviceBindings.value = next
      writeBindingsLocked(next)
      true
    }

  suspend fun clearAll() {
    mutex.withLock {
      loaded = true
      _profiles.value = emptyList()
      _activeState.value = ParametricEqState()
      _deviceBindings.value = emptyList()
      withContext(ioDispatcher) {
        gateway.delete(FILE_PROFILES)
        gateway.delete(FILE_STATE)
        gateway.delete(FILE_BINDINGS)
      }
    }
  }

  private suspend fun ensureLoadedLocked() {
    if (loaded) return
    loaded = true
    val (profiles, state, bindings) =
      withContext(ioDispatcher) {
        val loadedProfiles =
          gateway.readBytes(FILE_PROFILES)?.toString(Charsets.UTF_8)?.let(::parseProfiles).orEmpty()
        val loadedState =
          gateway.readBytes(FILE_STATE)?.toString(Charsets.UTF_8)?.let(::parseState) ?: ParametricEqState()
        val loadedBindings =
          gateway.readBytes(FILE_BINDINGS)?.toString(Charsets.UTF_8)?.let(::parseBindings).orEmpty()
        Triple(loadedProfiles, loadedState, loadedBindings)
      }
    _profiles.value = profiles
    _activeState.value = state
    _deviceBindings.value = bindings
  }

  private suspend fun writeProfilesLocked(list: List<PeqProfile>) {
    val content =
      buildString {
        appendLine("PEQ_PROFILES\t1")
        for (profile in list) {
          val s = profile.sanitized()
          append("PROFILE\t")
            .append(escape(s.id)).append('\t')
            .append(escape(s.name)).append('\t')
            .append(String.format(Locale.US, "%.4f", s.preampDb)).append('\t')
            .appendLine(s.bands.size)
          for (b in s.bands) {
            appendBandLine(this, b)
          }
        }
      }
    withContext(ioDispatcher) {
      gateway.writeBytes(FILE_PROFILES, content.toByteArray(Charsets.UTF_8))
    }
  }

  private suspend fun writeStateLocked(state: ParametricEqState) {
    val s = state.sanitized()
    val content =
      buildString {
        appendLine("PEQ_STATE\t1")
        append("STATE\t")
          .append(s.enabled).append('\t')
          .append(escape(s.activeProfileId.orEmpty())).append('\t')
          .appendLine(String.format(Locale.US, "%.4f", s.preampDb))
        for (b in s.bands) {
          appendBandLine(this, b)
        }
      }
    withContext(ioDispatcher) {
      gateway.writeBytes(FILE_STATE, content.toByteArray(Charsets.UTF_8))
    }
  }

  private suspend fun writeBindingsLocked(list: List<DeviceAudioBinding>) {
    val content =
      buildString {
        appendLine("DEVICE_BINDINGS\t1")
        for (b in list) {
          append("BIND\t")
            .append(escape(b.deviceKey)).append('\t')
            .append(escape(b.deviceDisplayName)).append('\t')
            .append(escape(b.peqProfileId.orEmpty())).append('\t')
            .appendLine(escape(b.bs2bPresetName.orEmpty()))
        }
      }
    withContext(ioDispatcher) {
      gateway.writeBytes(FILE_BINDINGS, content.toByteArray(Charsets.UTF_8))
    }
  }

  private fun appendBandLine(
    sb: StringBuilder,
    band: PeqBand,
  ) {
    val s = band.sanitized()
    sb.append("BAND\t")
      .append(s.enabled).append('\t')
      .append(s.type.name).append('\t')
      .append(String.format(Locale.US, "%.4f", s.frequencyHz)).append('\t')
      .append(String.format(Locale.US, "%.4f", s.gainDb)).append('\t')
      .appendLine(String.format(Locale.US, "%.4f", s.q))
  }

  private fun parseProfiles(raw: String): List<PeqProfile> {
    val result = ArrayList<PeqProfile>()
    var curId: String? = null
    var curName: String? = null
    var curPreamp = 0f
    val curBands = ArrayList<PeqBand>()

    fun flushProfile() {
      val id = curId ?: return
      val name = curName ?: return
      result.add(PeqProfile(id = id, name = name, preampDb = curPreamp, bands = curBands.toList()).sanitized())
      curId = null
      curName = null
      curPreamp = 0f
      curBands.clear()
    }

    for (line in raw.lineSequence()) {
      if (line.isBlank()) continue
      val cols = line.split('\t')
      when (cols.firstOrNull()) {
        "PROFILE" -> {
          flushProfile()
          if (cols.size >= 4) {
            curId = unescape(cols[1]).trim().takeIf { it.isNotEmpty() }
            curName = unescape(cols[2])
            curPreamp = cols[3].toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
          }
        }
        "BAND" -> parseBandCols(cols)?.let { if (curBands.size < PeqProfile.MAX_BANDS) curBands.add(it) }
      }
    }
    flushProfile()
    return result
  }

  private fun parseState(raw: String): ParametricEqState {
    var enabled = false
    var activeId: String? = null
    var preamp = 0f
    val bands = ArrayList<PeqBand>()

    for (line in raw.lineSequence()) {
      if (line.isBlank()) continue
      val cols = line.split('\t')
      when (cols.firstOrNull()) {
        "STATE" -> {
          if (cols.size >= 4) {
            enabled = cols[1].toBooleanStrictOrNull() ?: false
            activeId = unescape(cols[2]).trim().takeIf { it.isNotEmpty() }
            preamp = cols[3].toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
          }
        }
        "BAND" -> parseBandCols(cols)?.let { if (bands.size < PeqProfile.MAX_BANDS) bands.add(it) }
      }
    }
    return ParametricEqState(
      enabled = enabled,
      activeProfileId = activeId,
      preampDb = preamp,
      bands = bands,
    ).sanitized()
  }

  private fun parseBindings(raw: String): List<DeviceAudioBinding> {
    val result = ArrayList<DeviceAudioBinding>()
    for (line in raw.lineSequence()) {
      if (line.isBlank()) continue
      val cols = line.split('\t')
      if (cols.firstOrNull() == "BIND" && cols.size >= 5) {
        val key = unescape(cols[1]).trim()
        if (key.isEmpty()) continue
        result.add(
          DeviceAudioBinding(
            deviceKey = key,
            deviceDisplayName = unescape(cols[2]).ifBlank { key },
            peqProfileId = unescape(cols[3]).trim().takeIf { it.isNotEmpty() },
            bs2bPresetName = unescape(cols[4]).trim().takeIf { it.isNotEmpty() },
          ),
        )
      }
    }
    return result
  }

  private fun parseBandCols(cols: List<String>): PeqBand? {
    if (cols.size < 6) return null
    val enabled = cols[1].toBooleanStrictOrNull() ?: true
    val type = enumValues<BiquadFilterType>().firstOrNull { it.name == cols[2].trim() } ?: BiquadFilterType.PEAKING
    val freq = cols[3].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
    val gain = cols[4].toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
    val q = cols[5].toDoubleOrNull()?.takeIf { it.isFinite() } ?: BiquadFilter.DEFAULT_Q
    return PeqBand(enabled, type, freq, gain, q).sanitized()
  }

  private fun escape(value: String): String =
    buildString(value.length) {
      for (ch in value) {
        when (ch) {
          '%' -> append("%25")
          '\t' -> append("%09")
          '\n' -> append("%0A")
          '\r' -> append("%0D")
          else -> append(ch)
        }
      }
    }

  private fun unescape(value: String): String {
    if ('%' !in value) return value
    val out = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
      if (value[i] == '%' && i + 2 < value.length) {
        when (value.substring(i, i + 3).uppercase(Locale.ROOT)) {
          "%25" -> { out.append('%'); i += 3; continue }
          "%09" -> { out.append('\t'); i += 3; continue }
          "%0A" -> { out.append('\n'); i += 3; continue }
          "%0D" -> { out.append('\r'); i += 3; continue }
        }
      }
      out.append(value[i])
      i++
    }
    return out.toString()
  }

  private companion object {
    const val FILE_PROFILES = "peq_profiles.tsv"
    const val FILE_STATE = "peq_state.tsv"
    const val FILE_BINDINGS = "device_bindings.tsv"
  }
}
