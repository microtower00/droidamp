package com.droidamp.player.audio.audiophile

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Process
import com.droidamp.player.domain.model.AudioTrack
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface LoudnessScanOutcome {
  data class Success(val result: EbuR128Analyzer.LoudnessResult) : LoudnessScanOutcome

  data class Failed(val reason: String) : LoudnessScanOutcome
}

interface PcmTrackLoudnessScanner {
  suspend fun scanTrack(track: AudioTrack): LoudnessScanOutcome
}

/**
 * Offline MediaExtractor + MediaCodec decoder that feeds full-track PCM samples into [EbuR128Session].
 * Never modifies audio files or uses any network/microphone APIs.
 */
class AndroidMediaCodecLoudnessScanner(
  private val context: Context,
) : PcmTrackLoudnessScanner {

  override suspend fun scanTrack(track: AudioTrack): LoudnessScanOutcome =
    withContext(Dispatchers.IO) {
      if (!AudiophileFeatureFlags.ENABLE_EBU_R128_SCANNER) {
        return@withContext LoudnessScanOutcome.Failed("EBU R128 scanner disabled")
      }
      val uri = runCatching { Uri.parse(track.uriString) }.getOrNull()
        ?: return@withContext LoudnessScanOutcome.Failed("Invalid URI")

      val extractor = MediaExtractor()
      var codec: MediaCodec? = null
      val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
      runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
      try {
        extractor.setDataSource(context, uri, null)
        val audioIndex = findAudioTrackIndex(extractor)
        if (audioIndex < 0) {
          return@withContext LoudnessScanOutcome.Failed("No audio track found")
        }
        extractor.selectTrack(audioIndex)
        val inputFormat = extractor.getTrackFormat(audioIndex)
        val mime = inputFormat.getString(MediaFormat.KEY_MIME)
          ?: return@withContext LoudnessScanOutcome.Failed("Missing audio MIME type")

        codec = MediaCodec.createDecoderByType(mime)
        codec.configure(inputFormat, null, null, 0)
        codec.start()

        var sampleRate =
          if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
          } else {
            track.sampleRateHz.coerceAtLeast(8_000)
          }
        var channelCount =
          if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
          } else {
            2
          }
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        var session: EbuR128Session? = null

        val scratch = FloatScratchBuffer()
        val bufferInfo = MediaCodec.BufferInfo()
        var inputEos = false
        var outputEos = false

        while (!outputEos) {
          coroutineContext.ensureActive()

          if (!inputEos) {
            val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (inIdx >= 0) {
              val inBuffer = codec.getInputBuffer(inIdx)
              val sampleSize = if (inBuffer != null) extractor.readSampleData(inBuffer, 0) else -1
              if (sampleSize < 0) {
                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputEos = true
              } else {
                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                extractor.advance()
              }
            }
          }

          val outIdx = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
          when {
            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
              val outFormat = codec.outputFormat
              if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
              }
              if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                channelCount = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
              }
              pcmEncoding =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                  outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else {
                  AudioFormat.ENCODING_PCM_16BIT
                }
              session = EbuR128Session(sampleRate, channelCount)
            }
            outIdx >= 0 -> {
              val outBuffer = codec.getOutputBuffer(outIdx)
              if (outBuffer != null && bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                val activeSession = session ?: EbuR128Session(sampleRate, channelCount).also { session = it }
                outBuffer.position(bufferInfo.offset)
                outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                outBuffer.order(ByteOrder.LITTLE_ENDIAN)
                feedBufferToSession(activeSession, outBuffer, channelCount, pcmEncoding, scratch)
              }
              codec.releaseOutputBuffer(outIdx, false)
              if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                outputEos = true
              }
            }
          }
        }

        val result = session?.finish()
          ?: return@withContext LoudnessScanOutcome.Failed("Track silent or unmeasurable")
        LoudnessScanOutcome.Success(result)
      } catch (t: Throwable) {
        if (t is kotlinx.coroutines.CancellationException) throw t
        LoudnessScanOutcome.Failed(t.message ?: t.javaClass.simpleName)
      } finally {
        if (prevPriority != null) {
          runCatching { Process.setThreadPriority(prevPriority) }
        }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor.release() }
      }
    }

  private fun findAudioTrackIndex(extractor: MediaExtractor): Int {
    for (i in 0 until extractor.trackCount) {
      val format = extractor.getTrackFormat(i)
      val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
      if (mime.startsWith("audio/")) return i
    }
    return -1
  }

  private fun feedBufferToSession(
    session: EbuR128Session,
    buffer: java.nio.ByteBuffer,
    channelCount: Int,
    pcmEncoding: Int,
    scratch: FloatScratchBuffer,
  ) {
    val remaining = buffer.remaining()
    if (remaining <= 0 || channelCount <= 0) return

    when (pcmEncoding) {
      AudioFormat.ENCODING_PCM_FLOAT -> {
        val sampleCount = remaining / Float.SIZE_BYTES
        val frameCount = sampleCount / channelCount
        if (frameCount <= 0) return
        val totalSamples = frameCount * channelCount
        val floats = scratch.ensureCapacity(totalSamples)
        for (i in 0 until totalSamples) floats[i] = buffer.getFloat()
        session.processPcmFloat(floats, frameCount)
      }
      ENCODING_PCM_24BIT_PACKED -> {
        val sampleCount = remaining / 3
        val frameCount = sampleCount / channelCount
        if (frameCount <= 0) return
        val totalSamples = frameCount * channelCount
        val floats = scratch.ensureCapacity(totalSamples)
        for (i in 0 until totalSamples) {
          val b0 = buffer.get().toInt() and 0xFF
          val b1 = buffer.get().toInt() and 0xFF
          val b2 = buffer.get().toInt()
          val raw24 = b0 or (b1 shl 8) or (b2 shl 16)
          floats[i] = raw24 * INV_PCM24
        }
        session.processPcmFloat(floats, frameCount)
      }
      ENCODING_PCM_32BIT -> {
        val sampleCount = remaining / Int.SIZE_BYTES
        val frameCount = sampleCount / channelCount
        if (frameCount <= 0) return
        val totalSamples = frameCount * channelCount
        val floats = scratch.ensureCapacity(totalSamples)
        for (i in 0 until totalSamples) {
          floats[i] = (buffer.getInt().toDouble() * INV_PCM32).toFloat()
        }
        session.processPcmFloat(floats, frameCount)
      }
      else -> {
        val sampleCount = remaining / Short.SIZE_BYTES
        val frameCount = sampleCount / channelCount
        if (frameCount <= 0) return
        val totalSamples = frameCount * channelCount
        val floats = scratch.ensureCapacity(totalSamples)
        for (i in 0 until totalSamples) floats[i] = buffer.getShort() * INV_PCM16
        session.processPcmFloat(floats, frameCount)
      }
    }
  }

  private class FloatScratchBuffer {
    var array: FloatArray = FloatArray(0)
      private set

    fun ensureCapacity(required: Int): FloatArray {
      if (array.size < required) {
        array = FloatArray(required)
      }
      return array
    }
  }

  companion object {
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val ENCODING_PCM_24BIT_PACKED = 21
    private const val ENCODING_PCM_32BIT = 22
    private const val INV_PCM16 = 1f / 32768f
    private const val INV_PCM24 = 1f / 8_388_608f
    private const val INV_PCM32 = 1.0 / 2_147_483_648.0
  }
}
