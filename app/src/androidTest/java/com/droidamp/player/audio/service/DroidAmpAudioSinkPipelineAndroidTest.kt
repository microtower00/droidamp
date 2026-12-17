package com.droidamp.player.audio.service

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.VisualizerMode
import com.droidamp.player.domain.model.WinampEqSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class DroidAmpAudioSinkPipelineAndroidTest {

  @Test
  fun renderersFactory_doesNotReportDirectFloatInputSupport_soMediaCodecWillNotBypassDsp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val factory = DroidAmpAudioRenderersFactory(context, DroidAmpDspChain())
    val buildAudioSinkMethod =
      DroidAmpAudioRenderersFactory::class.java.getDeclaredMethod(
        "buildAudioSink",
        Context::class.java,
        Boolean::class.javaPrimitiveType,
        Boolean::class.javaPrimitiveType,
      ).apply { isAccessible = true }
    var support = AudioSink.SINK_FORMAT_UNSUPPORTED
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      val sink = buildAudioSinkMethod.invoke(factory, context, true, false) as AudioSink
      sink.setClock(Clock.DEFAULT)
      var primaryError: Throwable? = null
      try {
        support = sink.getFormatSupport(pcmFormat(C.ENCODING_PCM_FLOAT))
      } catch (t: Throwable) {
        primaryError = t
        throw t
      } finally {
        if (primaryError != null) {
          runCatching { sink.release() }.onFailure { primaryError.addSuppressed(it) }
        } else {
          sink.release()
        }
      }
    }
    assertNotEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, support)
  }

  @Test
  fun defaultAudioSink_executesWinampEqAndOutputsPcmFloat_acrossPcm16Pcm24AndPcmFloatInputs() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val encodings = listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_FLOAT)
    for (encoding in encodings) {
      val flatResult = runSineThroughSink(context = context, encoding = encoding, oneKhzGainDb = 0f)
      val boostResult = runSineThroughSink(context = context, encoding = encoding, oneKhzGainDb = 9f)
      val cutResult = runSineThroughSink(context = context, encoding = encoding, oneKhzGainDb = -9f)

      assertEquals(
        "Expected 32-bit PCM float output for input encoding=$encoding",
        C.ENCODING_PCM_FLOAT,
        flatResult.outputEncoding,
      )
      assertEquals(C.ENCODING_PCM_FLOAT, boostResult.outputEncoding)
      assertEquals(C.ENCODING_PCM_FLOAT, cutResult.outputEncoding)

      assertTrue(
        "Boosted 1kHz EQ pass should be > 2.0x flat RMS for encoding=$encoding " +
          "(flat=${flatResult.tailRms}, boost=${boostResult.tailRms})",
        boostResult.tailRms > flatResult.tailRms * 2.0,
      )
      assertTrue(
        "Cut 1kHz EQ pass should be < 0.5x flat RMS for encoding=$encoding " +
          "(flat=${flatResult.tailRms}, cut=${cutResult.tailRms})",
        cutResult.tailRms < flatResult.tailRms * 0.5,
      )
      assertTrue(
        "Expected VisualizerTapProcessor to measure live RMS for encoding=$encoding " +
          "(got ${flatResult.visualizerLeftRmsDb} dB)",
        flatResult.visualizerLeftRmsDb > -30f,
      )
    }
  }

  private data class SinkPassResult(
    val outputEncoding: Int,
    val tailRms: Double,
    val visualizerLeftRmsDb: Float,
  )

  private fun runSineThroughSink(
    context: Context,
    encoding: Int,
    oneKhzGainDb: Float,
  ): SinkPassResult {
    val bands =
      MutableList(WinampEqSpec.BAND_COUNT) { 0f }.apply {
        this[4] = oneKhzGainDb // 1 kHz center band
      }
    val chain =
      DroidAmpDspChain().apply {
        setVolume(PlaybackState.MAX_VOLUME)
        setVisualizerConfig(mode = VisualizerMode.SPECTRUM, capturePcm = true)
        applyEqualizerState(EqualizerState(enabled = true, preampDb = 0f, bandsDb = bands))
      }
    val provider = FakeAudioOutputProvider()
    val sink =
      DroidAmpAudioRenderersFactory.configureAudioSinkBuilder(
        builder = DefaultAudioSink.Builder(context).setAudioOutputProvider(provider),
        dspChain = chain,
        lowLatencyPcmBuffer = false,
        enableAudioOutputPlaybackParams = false,
      ).build().apply {
        setClock(Clock.DEFAULT)
      }
    try {
      sink.configure(AudioSink.AudioSinkConfig.Builder(pcmFormat(encoding)).build())
      sink.play()

      val inputBuffer = generateStereoSineBuffer(encoding = encoding, freqHz = 1_000.0, frames = 2_048)
      var accepted = false
      for (attempt in 0 until 16) {
        if (sink.handleBuffer(inputBuffer, attempt.toLong() * 1_000L, 1)) {
          accepted = true
          break
        }
      }
      assertTrue("DefaultAudioSink did not accept input buffer for encoding=$encoding", accepted)
      sink.playToEndOfStream()

      val outputConfig = provider.lastOutputConfig
      assertNotNull("Expected AudioOutputProvider.getOutputConfig call for encoding=$encoding", outputConfig)
      val captured = provider.lastOutput?.capturedBytes?.toByteArray() ?: ByteArray(0)
      val tailRms = measureTailFloatRms(captured, tailStereoFrames = 512)
      val visFrame = chain.readVisualizerFrame(isPlaying = true)
      return SinkPassResult(
        outputEncoding = outputConfig!!.encoding,
        tailRms = tailRms,
        visualizerLeftRmsDb = visFrame.leftRmsDb,
      )
    } finally {
      sink.release()
    }
  }

  private fun pcmFormat(pcmEncoding: Int): Format =
    Format.Builder()
      .setSampleMimeType(MimeTypes.AUDIO_RAW)
      .setSampleRate(44_100)
      .setChannelCount(2)
      .setPcmEncoding(pcmEncoding)
      .build()

  private fun generateStereoSineBuffer(
    encoding: Int,
    freqHz: Double,
    frames: Int,
    sampleRateHz: Int = 44_100,
    amplitude: Double = 0.15,
  ): ByteBuffer {
    val bytesPerSample =
      when (encoding) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_FLOAT -> 4
        else -> error("Unsupported test encoding: $encoding")
      }
    val buffer = ByteBuffer.allocateDirect(frames * 2 * bytesPerSample).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until frames) {
      val s = sin(2.0 * PI * freqHz * i / sampleRateHz) * amplitude
      repeat(2) {
        when (encoding) {
          C.ENCODING_PCM_16BIT -> {
            val q = (s * 32768.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            buffer.putShort(q)
          }
          C.ENCODING_PCM_24BIT -> {
            val q = (s * 8388608.0).roundToInt().coerceIn(-8_388_608, 8_388_607)
            buffer.put((q and 0xFF).toByte())
            buffer.put(((q ushr 8) and 0xFF).toByte())
            buffer.put(((q ushr 16) and 0xFF).toByte())
          }
          C.ENCODING_PCM_FLOAT -> buffer.putFloat(s.toFloat())
        }
      }
    }
    buffer.flip()
    return buffer
  }

  private fun measureTailFloatRms(
    pcmFloatBytes: ByteArray,
    tailStereoFrames: Int,
  ): Double {
    val totalSamples = pcmFloatBytes.size / 4
    val tailSamples = minOf(totalSamples, tailStereoFrames * 2)
    assertTrue("Expected at least $tailSamples captured float samples, got $totalSamples", tailSamples > 0)
    val startByteOffset = (totalSamples - tailSamples) * 4
    val bb = ByteBuffer.wrap(pcmFloatBytes, startByteOffset, tailSamples * 4).order(ByteOrder.LITTLE_ENDIAN)
    var sumSq = 0.0
    for (i in 0 until tailSamples) {
      val sample = bb.getFloat().toDouble()
      assertTrue("Output sample must be finite", sample.isFinite())
      sumSq += sample * sample
    }
    return sqrt(sumSq / tailSamples.toDouble())
  }

  private class FakeAudioOutputProvider : AudioOutputProvider {
    var lastOutputConfig: AudioOutputProvider.OutputConfig? = null
    var lastOutput: FakeAudioOutput? = null

    override fun getFormatSupport(
      formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.FormatSupport {
      val pcmEncoding = formatConfig.format.pcmEncoding
      val supportLevel =
        if (pcmEncoding == C.ENCODING_PCM_16BIT || formatConfig.enableHighResolutionPcmOutput) {
          AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY
        } else {
          AudioOutputProvider.FORMAT_UNSUPPORTED
        }
      return AudioOutputProvider.FormatSupport.Builder()
        .setFormatSupportLevel(supportLevel)
        .build()
    }

    override fun getOutputConfig(
      formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.OutputConfig {
      val channelMask =
        when (formatConfig.format.channelCount) {
          1 -> AudioFormat.CHANNEL_OUT_MONO
          else -> AudioFormat.CHANNEL_OUT_STEREO
        }
      val config =
        AudioOutputProvider.OutputConfig.Builder()
          .setSampleRate(formatConfig.format.sampleRate)
          .setChannelMask(channelMask)
          .setEncoding(formatConfig.format.pcmEncoding)
          .setBufferSize(16_384)
          .setAudioSessionId(C.AUDIO_SESSION_ID_UNSET)
          .build()
      lastOutputConfig = config
      return config
    }

    override fun getAudioOutput(outputConfig: AudioOutputProvider.OutputConfig): AudioOutput =
      FakeAudioOutput(outputConfig).also { lastOutput = it }

    override fun addListener(listener: AudioOutputProvider.Listener) = Unit

    override fun removeListener(listener: AudioOutputProvider.Listener) = Unit

    override fun hasPendingReleases(): Boolean = false

    override fun release() = Unit

    override fun setClock(clock: Clock) = Unit
  }

  private class FakeAudioOutput(
    private val config: AudioOutputProvider.OutputConfig,
  ) : AudioOutput {
    val capturedBytes = ByteArrayOutputStream()

    override fun addListener(listener: AudioOutput.Listener) = Unit

    override fun removeListener(listener: AudioOutput.Listener) = Unit

    override fun isOffloadedPlayback(): Boolean = false

    override fun isStalled(): Boolean = false

    override fun getPositionUs(): Long = 0L

    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT

    override fun setPlaybackParameters(playbackParams: PlaybackParameters) = Unit

    override fun setVolume(volume: Float) = Unit

    override fun attachAuxEffect(effectId: Int) = Unit

    override fun setAuxEffectSendLevel(level: Float) = Unit

    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) = Unit

    override fun setPlayerId(playerId: PlayerId) = Unit

    override fun getAudioSessionId(): Int = C.AUDIO_SESSION_ID_UNSET

    override fun getSampleRate(): Int = config.sampleRate

    override fun getBufferSizeInFrames(): Long = 2_048L

    override fun setOffloadDelayPadding(
      encoderDelay: Int,
      encoderPadding: Int,
    ) = Unit

    override fun setOffloadEndOfStream() = Unit

    override fun play() = Unit

    override fun pause() = Unit

    override fun stop() = Unit

    override fun flush() = Unit

    override fun release() = Unit

    override fun canReuseAudioOutput(
      currentOutputConfig: AudioOutputProvider.OutputConfig,
      newFormatConfig: AudioOutputProvider.FormatConfig,
      newOutputConfig: AudioOutputProvider.OutputConfig,
    ): Boolean = false

    override fun write(
      buffer: ByteBuffer,
      encodedAccessUnitCount: Int,
      presentationTimeUs: Long,
    ): Boolean {
      val len = buffer.remaining()
      if (len > 0) {
        val chunk = ByteArray(len)
        buffer.get(chunk)
        capturedBytes.write(chunk)
      }
      return true
    }
  }
}
