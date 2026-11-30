package com.droidamp.player.audio.audiophile

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import androidx.annotation.RequiresApi
import com.droidamp.player.domain.model.UsbDacOutputMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UsbDacMixerCandidate(
  val sampleRateHz: Int,
  val channelMask: Int,
  val encoding: Int,
  val isBitPerfect: Boolean,
)

data class UsbDacRouteStatus(
  val isUsbDacConnected: Boolean = false,
  val deviceName: String = "",
  val requestedMode: UsbDacOutputMode = UsbDacOutputMode.NATIVE_RATE_DSP,
  val activeMode: UsbDacOutputMode = UsbDacOutputMode.STANDARD,
  val activeSampleRateHz: Int = 0,
  val activeBitDepth: Int = 0,
  val isBitPerfectActive: Boolean = false,
  val isVolumeFixed: Boolean = false,
  val supportedSampleRatesHz: List<Int> = emptyList(),
)

interface UsbDacAudioRouter {
  val routeStatus: StateFlow<UsbDacRouteStatus>

  fun updateRoute(
    mode: UsbDacOutputMode,
    sampleRateHz: Int,
    bitDepth: Int,
    channelCount: Int,
  ): UsbDacRouteStatus

  fun clearPreferredRoute()
}

object NoOpUsbDacAudioRouter : UsbDacAudioRouter {
  private val _status = MutableStateFlow(UsbDacRouteStatus())
  override val routeStatus: StateFlow<UsbDacRouteStatus> = _status.asStateFlow()

  override fun updateRoute(
    mode: UsbDacOutputMode,
    sampleRateHz: Int,
    bitDepth: Int,
    channelCount: Int,
  ): UsbDacRouteStatus {
    val updated =
      UsbDacRouteStatus(
        requestedMode = mode,
        activeMode = UsbDacOutputMode.STANDARD,
        activeSampleRateHz = sampleRateHz,
        activeBitDepth = bitDepth,
      )
    _status.value = updated
    return updated
  }

  override fun clearPreferredRoute() {
    _status.value = UsbDacRouteStatus()
  }
}

/**
 * Pure-Kotlin USB mixer selection policy testable completely on the JVM without Android framework classes.
 */
object UsbDacMixerPolicy {
  fun selectBestCandidate(
    mode: UsbDacOutputMode,
    desiredSampleRateHz: Int,
    candidates: List<UsbDacMixerCandidate>,
    enableUsbBitPerfectFlag: Boolean = AudiophileFeatureFlags.ENABLE_USB_BIT_PERFECT,
  ): UsbDacMixerCandidate? {
    if (candidates.isEmpty() || mode == UsbDacOutputMode.STANDARD) return null
    val wantBitPerfect = mode == UsbDacOutputMode.BIT_PERFECT_USB && enableUsbBitPerfectFlag
    val pool =
      if (wantBitPerfect) {
        candidates.filter { it.isBitPerfect }.ifEmpty { candidates.filter { !it.isBitPerfect } }
      } else {
        candidates.filter { !it.isBitPerfect }.ifEmpty { candidates }
      }
    if (pool.isEmpty()) return null
    val targetRate = desiredSampleRateHz.takeIf { it > 0 } ?: 44_100
    return pool.firstOrNull { it.sampleRateHz == targetRate }
      ?: pool.filter { it.sampleRateHz >= targetRate }.minByOrNull { it.sampleRateHz }
      ?: pool.maxByOrNull { it.sampleRateHz }
  }
}

/**
 * Android 14+ (API 34+) USB DAC mixer attribute controller using only standard Android [AudioManager]
 * APIs — zero extra manifest permissions required.
 */
class AndroidUsbDacAudioRouter(
  context: Context,
) : UsbDacAudioRouter {
  private val appContext = context.applicationContext
  private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  private val mediaAudioAttributes =
    AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_MEDIA)
      .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
      .build()

  private val _routeStatus = MutableStateFlow(UsbDacRouteStatus())
  override val routeStatus: StateFlow<UsbDacRouteStatus> = _routeStatus.asStateFlow()

  private var lastAppliedDeviceId: Int = -1

  override fun updateRoute(
    mode: UsbDacOutputMode,
    sampleRateHz: Int,
    bitDepth: Int,
    channelCount: Int,
  ): UsbDacRouteStatus {
    val usbSink = findUsbSinkDevice()
    val volumeFixed = runCatching { audioManager.isVolumeFixed }.getOrDefault(false)

    if (usbSink == null) {
      clearPreferredRouteInternal()
      val status =
        UsbDacRouteStatus(
          isUsbDacConnected = false,
          requestedMode = mode,
          activeMode = UsbDacOutputMode.STANDARD,
          activeSampleRateHz = sampleRateHz,
          activeBitDepth = bitDepth,
          isBitPerfectActive = false,
          isVolumeFixed = volumeFixed,
        )
      _routeStatus.value = status
      return status
    }

    val deviceName = usbSink.productName?.toString()?.trim().orEmpty().ifEmpty { "USB DAC" }
    val supportedRates = readSupportedSampleRates(usbSink)

    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || mode == UsbDacOutputMode.STANDARD) {
      Api34MixerBridge.clear(audioManager, mediaAudioAttributes, usbSink)
      val status =
        UsbDacRouteStatus(
          isUsbDacConnected = true,
          deviceName = deviceName,
          requestedMode = mode,
          activeMode = UsbDacOutputMode.STANDARD,
          activeSampleRateHz = sampleRateHz,
          activeBitDepth = bitDepth,
          isBitPerfectActive = false,
          isVolumeFixed = volumeFixed,
          supportedSampleRatesHz = supportedRates,
        )
      _routeStatus.value = status
      return status
    }

    val result =
      Api34MixerBridge.applyPreferred(
        audioManager = audioManager,
        attributes = mediaAudioAttributes,
        device = usbSink,
        requestedMode = mode,
        desiredSampleRateHz = sampleRateHz,
      )
    lastAppliedDeviceId = usbSink.id

    val status =
      UsbDacRouteStatus(
        isUsbDacConnected = true,
        deviceName = deviceName,
        requestedMode = mode,
        activeMode = result.activeMode,
        activeSampleRateHz = result.appliedSampleRateHz.takeIf { it > 0 } ?: sampleRateHz,
        activeBitDepth = bitDepth,
        isBitPerfectActive = result.activeMode == UsbDacOutputMode.BIT_PERFECT_USB,
        isVolumeFixed = volumeFixed,
        supportedSampleRatesHz = supportedRates,
      )
    _routeStatus.value = status
    return status
  }

  override fun clearPreferredRoute() {
    clearPreferredRouteInternal()
    _routeStatus.value = UsbDacRouteStatus()
  }

  private fun clearPreferredRouteInternal() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
    val targetId = lastAppliedDeviceId
    if (targetId < 0) return
    val usbSink =
      runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
          .firstOrNull { it.isSink && it.id == targetId }
      }.getOrNull() ?: findUsbSinkDevice()
    if (usbSink != null) {
      Api34MixerBridge.clear(audioManager, mediaAudioAttributes, usbSink)
    }
    lastAppliedDeviceId = -1
  }

  private fun findUsbSinkDevice(): AudioDeviceInfo? =
    runCatching {
      audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .firstOrNull {
          it.isSink &&
            (it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET)
        }
    }.getOrNull()

  private fun readSupportedSampleRates(device: AudioDeviceInfo): List<Int> =
    runCatching { device.sampleRates.filter { it > 0 }.distinct().sorted() }.getOrDefault(emptyList())

  private data class MixerApplyResult(
    val activeMode: UsbDacOutputMode,
    val appliedSampleRateHz: Int,
  )

  private object Api34MixerBridge {
    fun clear(
      audioManager: AudioManager,
      attributes: AudioAttributes,
      device: AudioDeviceInfo,
    ) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
      clearApi34(audioManager, attributes, device)
    }

    fun applyPreferred(
      audioManager: AudioManager,
      attributes: AudioAttributes,
      device: AudioDeviceInfo,
      requestedMode: UsbDacOutputMode,
      desiredSampleRateHz: Int,
    ): MixerApplyResult {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        return MixerApplyResult(UsbDacOutputMode.STANDARD, desiredSampleRateHz)
      }
      return applyPreferredApi34(audioManager, attributes, device, requestedMode, desiredSampleRateHz)
    }

    // MODIFY_AUDIO_SETTINGS is intentionally omitted to preserve the strictly offline manifest
    // invariant; runCatching falls back cleanly if the platform rejects mixer calls.
    @SuppressLint("MissingPermission")
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun clearApi34(
      audioManager: AudioManager,
      attributes: AudioAttributes,
      device: AudioDeviceInfo,
    ) {
      runCatching { audioManager.clearPreferredMixerAttributes(attributes, device) }
    }

    @SuppressLint("MissingPermission")
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun applyPreferredApi34(
      audioManager: AudioManager,
      attributes: AudioAttributes,
      device: AudioDeviceInfo,
      requestedMode: UsbDacOutputMode,
      desiredSampleRateHz: Int,
    ): MixerApplyResult {
      val supported =
        runCatching { audioManager.getSupportedMixerAttributes(device) }.getOrDefault(emptyList())
      if (supported.isEmpty()) {
        return MixerApplyResult(UsbDacOutputMode.STANDARD, desiredSampleRateHz)
      }
      val candidates =
        supported.map { attr ->
          UsbDacMixerCandidate(
            sampleRateHz = attr.format.sampleRate,
            channelMask = attr.format.channelMask,
            encoding = attr.format.encoding,
            isBitPerfect = attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT,
          )
        }
      val chosenCandidate =
        UsbDacMixerPolicy.selectBestCandidate(requestedMode, desiredSampleRateHz, candidates)
          ?: return MixerApplyResult(UsbDacOutputMode.STANDARD, desiredSampleRateHz)

      val matchedAttr =
        supported.firstOrNull { attr ->
          attr.format.sampleRate == chosenCandidate.sampleRateHz &&
            attr.format.channelMask == chosenCandidate.channelMask &&
            attr.format.encoding == chosenCandidate.encoding &&
            (attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) == chosenCandidate.isBitPerfect
        } ?: return MixerApplyResult(UsbDacOutputMode.STANDARD, desiredSampleRateHz)

      val accepted =
        runCatching {
          audioManager.setPreferredMixerAttributes(attributes, device, matchedAttr)
        }.getOrDefault(false)

      if (!accepted) {
        return MixerApplyResult(UsbDacOutputMode.STANDARD, desiredSampleRateHz)
      }
      val resolvedMode =
        if (chosenCandidate.isBitPerfect) UsbDacOutputMode.BIT_PERFECT_USB else UsbDacOutputMode.NATIVE_RATE_DSP
      return MixerApplyResult(resolvedMode, chosenCandidate.sampleRateHz)
    }
  }
}
