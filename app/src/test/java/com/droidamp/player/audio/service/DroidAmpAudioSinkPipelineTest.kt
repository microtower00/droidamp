package com.droidamp.player.audio.service

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import com.droidamp.player.audio.audiophile.FloatPipelineNormalizerProcessor
import com.droidamp.player.audio.audiophile.OutputDitherProcessor
import com.droidamp.player.audio.dsp.VisualizerTapProcessor
import com.droidamp.player.audio.dsp.WinampTenBandEqProcessor
import com.droidamp.player.domain.model.EqualizerState
import com.droidamp.player.domain.model.PlaybackState
import com.droidamp.player.domain.model.VisualizerMode
import com.droidamp.player.domain.model.WinampEqSpec
import com.google.common.collect.ImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(UnstableApi::class)
class DroidAmpAudioSinkPipelineTest {

  @Test
  fun renderersFactory_disablesMedia3FloatSinkFlag_andChainOmitsSilenceSkippingAndSonic() {
    assertFalse(
      "Media3 DefaultAudioSink.setEnableFloatOutput must stay false so DefaultAudioSink.configure " +
        "never skips audioProcessorChain",
      DroidAmpAudioRenderersFactory.ENABLE_MEDIA3_SINK_FLOAT_OUTPUT,
    )

    val chain = DroidAmpDspChain()
    val processorChain = DroidAmpAudioProcessorChain(chain.asArray())
    val processors = processorChain.audioProcessors

    assertEquals(9, processors.size)
    assertTrue(processors.any { it is FloatPipelineNormalizerProcessor })
    assertTrue(processors.any { it is WinampTenBandEqProcessor })
    assertTrue(processors.any { it is VisualizerTapProcessor })
    assertTrue(processors.any { it is OutputDitherProcessor })
    assertTrue(processors.none { it is SilenceSkippingAudioProcessor })
    assertTrue(processors.none { it is SonicAudioProcessor })

    assertFalse(processorChain.applySkipSilenceEnabled(true))
    assertEquals(
      PlaybackParameters.DEFAULT,
      processorChain.applyPlaybackParameters(PlaybackParameters(1.5f)),
    )
  }

  @Test
  fun audioProcessingPipeline_withDroidAmpChain_executesWinampEqAndOutputsPcmFloat_acrossPcm16Pcm24AndPcmFloatInputs() {
    val encodings = listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_FLOAT)
    for (encoding in encodings) {
      val flatResult = runSineThroughPipeline(encoding = encoding, oneKhzGainDb = 0f)
      val boostResult = runSineThroughPipeline(encoding = encoding, oneKhzGainDb = 9f)
      val cutResult = runSineThroughPipeline(encoding = encoding, oneKhzGainDb = -9f)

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

  private data class PipelinePassResult(
    val outputEncoding: Int,
    val tailRms: Double,
    val visualizerLeftRmsDb: Float,
  )

  private fun runSineThroughPipeline(
    encoding: Int,
    oneKhzGainDb: Float,
  ): PipelinePassResult {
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
    val processorChain = DroidAmpAudioProcessorChain(chain.asArray())
    val pipeline = AudioProcessingPipeline(ImmutableList.copyOf(processorChain.audioProcessors.asList()))
    try {
      val configuredOut = pipeline.configure(AudioProcessor.AudioFormat(44_100, 2, encoding))
      pipeline.flush(AudioProcessor.StreamMetadata.DEFAULT)
      assertTrue("Expected AudioProcessingPipeline to be operational for encoding=$encoding", pipeline.isOperational)

      val inputBuffer = generateStereoSineBuffer(encoding = encoding, freqHz = 1_000.0, frames = 2_048)
      val captured = ByteArrayOutputStream()

      var inputGuard = 0
      while (inputBuffer.hasRemaining() && inputGuard++ < 64) {
        pipeline.queueInput(inputBuffer)
        drainOutput(pipeline, captured)
      }
      assertFalse("Pipeline should consume full input buffer", inputBuffer.hasRemaining())

      pipeline.queueEndOfStream()
      var eosGuard = 0
      while (!pipeline.isEnded && eosGuard++ < 64) {
        val hadBytes = drainOutput(pipeline, captured)
        if (!hadBytes && !pipeline.isEnded) {
          pipeline.queueInput(AudioProcessor.EMPTY_BUFFER)
          drainOutput(pipeline, captured)
        }
      }
      drainOutput(pipeline, captured)

      val tailRms = measureTailFloatRms(captured.toByteArray(), tailStereoFrames = 512)
      val visFrame = chain.readVisualizerFrame(isPlaying = true)
      return PipelinePassResult(
        outputEncoding = configuredOut.encoding,
        tailRms = tailRms,
        visualizerLeftRmsDb = visFrame.leftRmsDb,
      )
    } finally {
      pipeline.reset()
    }
  }

  private fun drainOutput(
    pipeline: AudioProcessingPipeline,
    sink: ByteArrayOutputStream,
  ): Boolean {
    var drainedAny = false
    while (true) {
      val out = pipeline.output
      val rem = out.remaining()
      if (rem <= 0) break
      val chunk = ByteArray(rem)
      out.get(chunk)
      sink.write(chunk)
      drainedAny = true
    }
    return drainedAny
  }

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
}
