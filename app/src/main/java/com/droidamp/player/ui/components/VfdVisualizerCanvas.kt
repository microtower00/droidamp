package com.droidamp.player.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.droidamp.player.domain.model.VisualizerFrame
import com.droidamp.player.domain.model.VisualizerMode
import com.droidamp.player.skin.LocalDroidAmpSkin
import com.droidamp.player.skin.VisualizerPalette
import kotlin.math.roundToInt

private const val SPECTRUM_LED_ROWS = 16
private const val VU_SEG_COUNT = 18
private const val VFD_DOT_STEP = 5f

/**
 * 60fps Winamp VFD Visualizer supporting 19-band Spectrum Analyzer (with peak dots),
 * real-time Oscilloscope, L/R True-Peak & RMS VU meters, and Off mode —
 * driven exclusively by the 24-entry `viscolor.txt` LUT.
 */
@Composable
fun VfdVisualizerCanvas(
  frame: VisualizerFrame,
  mode: VisualizerMode,
  onCycleMode: () -> Unit,
  modifier: Modifier = Modifier,
) {
  VfdVisualizerCanvas(
    frameProvider = { frame },
    mode = mode,
    onCycleMode = onCycleMode,
    modifier = modifier,
  )
}

@Composable
fun VfdVisualizerCanvas(
  frameProvider: () -> VisualizerFrame,
  mode: VisualizerMode,
  onCycleMode: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val skin = LocalDroidAmpSkin.current
  val droidHaptics = rememberDroidAmpHaptics()
  val vis = skin.visualizer
  val latestModeState = rememberUpdatedState(mode)
  val latestFrameProviderState = rememberUpdatedState(frameProvider)

  val ledRowColors =
    remember(vis) {
      Array(SPECTRUM_LED_ROWS) { row -> vis.spectrumColorForLevel(row / (SPECTRUM_LED_ROWS - 1).toFloat()) }
    }
  val vuSegColors =
    remember(vis) {
      Array(VU_SEG_COUNT) { s -> vis.spectrumColorForLevel(s / (VU_SEG_COUNT - 1).toFloat()) }
    }
  val oscPath = remember { Path() }
  val oscStroke = remember { Stroke(width = 2f) }

  Spacer(
    modifier =
      modifier
        .fillMaxSize()
        .semantics { contentDescription = "Visualizer mode ${mode.name}" }
        .clickable(role = Role.Button) {
          droidHaptics.performSwitchClick()
          onCycleMode()
        }
        .graphicsLayer {}
        .drawWithCache {
          val w = size.width.roundToInt().coerceAtLeast(1)
          val h = size.height.roundToInt().coerceAtLeast(1)
          val backdropBitmap = ImageBitmap(w, h)
          val offscreenCanvas = ComposeCanvas(backdropBitmap)
          val bgPaint = Paint().apply { color = vis.background }
          offscreenCanvas.drawRect(0f, 0f, size.width, size.height, bgPaint)
          val dotPaint = Paint().apply { color = vis.gridDot }
          var gx = VFD_DOT_STEP
          while (gx < size.width) {
            var gy = VFD_DOT_STEP
            while (gy < size.height) {
              offscreenCanvas.drawRect(gx, gy, gx + 1.2f, gy + 1.2f, dotPaint)
              gy += VFD_DOT_STEP
            }
            gx += VFD_DOT_STEP
          }

          onDrawBehind {
            drawImage(backdropBitmap)

            val activeMode = latestModeState.value
            val frame =
              if (activeMode != VisualizerMode.OFF) {
                latestFrameProviderState.value()
              } else {
                VisualizerFrame.SILENT
              }

            when (activeMode) {
              VisualizerMode.SPECTRUM -> {
                val barCount = frame.spectrumBars.size.coerceAtLeast(1)
                val gap = 2f
                val barWidth = ((size.width - gap * (barCount - 1)) / barCount).coerceAtLeast(2f)
                val rowGap = 1.2f
                val rowHeight =
                  ((size.height - rowGap * (SPECTRUM_LED_ROWS - 1)) / SPECTRUM_LED_ROWS).coerceAtLeast(1.5f)

                for (i in 0 until barCount) {
                  val level = frame.spectrumBars[i].coerceIn(0f, 1f)
                  val litRows = (level * SPECTRUM_LED_ROWS).roundToInt().coerceIn(0, SPECTRUM_LED_ROWS)
                  val x = i * (barWidth + gap)

                  for (row in 0 until litRows) {
                    val y = size.height - (row + 1) * rowHeight - row * rowGap
                    drawRect(
                      color = ledRowColors[row],
                      topLeft = Offset(x, y),
                      size = Size(barWidth, rowHeight),
                    )
                  }

                  val peak = frame.peakDots.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                  if (peak > 0.03f) {
                    val peakRow = (peak * (SPECTRUM_LED_ROWS - 1)).roundToInt().coerceIn(0, SPECTRUM_LED_ROWS - 1)
                    val peakY = size.height - (peakRow + 1) * rowHeight - peakRow * rowGap
                    drawRect(
                      color = vis.peakCap,
                      topLeft = Offset(x, peakY),
                      size = Size(barWidth, rowHeight),
                    )
                  }
                }
              }
              VisualizerMode.OSCILLOSCOPE -> {
                val samples = frame.waveform
                if (samples.size >= 2) {
                  val centerY = size.height * 0.5f
                  val amp = size.height * 0.44f
                  val stepX = size.width / (samples.size - 1)
                  oscPath.rewind()
                  oscPath.moveTo(0f, centerY - samples[0].coerceIn(-1f, 1f) * amp)
                  for (i in 1 until samples.size) {
                    val x = i * stepX
                    val y = centerY - samples[i].coerceIn(-1f, 1f) * amp
                    oscPath.lineTo(x, y)
                  }
                  drawPath(path = oscPath, color = vis.oscilloscopePrimary, style = oscStroke)
                }
              }
              VisualizerMode.VU_TRUE_PEAK -> {
                val segGap = 1.5f
                val leftPad = 10f
                val rightPad = 2f
                val barAreaW = (size.width - leftPad - rightPad).coerceAtLeast(16f)
                val segW = ((barAreaW - segGap * (VU_SEG_COUNT - 1)) / VU_SEG_COUNT).coerceAtLeast(1.5f)
                val topPad = 4f
                val bottomReserve = if (frame.limiterGainReductionDb > 0.1f) 5f else 3f
                val rowGap = 4f
                val rowH = ((size.height - topPad - bottomReserve - rowGap) * 0.5f).coerceAtLeast(4f)
                val minDb = -48f

                drawVuChannelMeter(
                  vis = vis,
                  segColors = vuSegColors,
                  rmsDb = frame.leftRmsDb,
                  peakHoldDbtp = frame.leftPeakHoldDbtp,
                  yTop = topPad,
                  leftPad = leftPad,
                  segW = segW,
                  segGap = segGap,
                  rowH = rowH,
                  minDb = minDb,
                  isLeft = true,
                )
                drawVuChannelMeter(
                  vis = vis,
                  segColors = vuSegColors,
                  rmsDb = frame.rightRmsDb,
                  peakHoldDbtp = frame.rightPeakHoldDbtp,
                  yTop = topPad + rowH + rowGap,
                  leftPad = leftPad,
                  segW = segW,
                  segGap = segGap,
                  rowH = rowH,
                  minDb = minDb,
                  isLeft = false,
                )

                if (frame.limiterGainReductionDb > 0.1f) {
                  val grNorm = (frame.limiterGainReductionDb / 12f).coerceIn(0f, 1f)
                  val grW = barAreaW * grNorm
                  val grY = size.height - 2.5f
                  drawRect(
                    color = vis.peakCap.copy(alpha = 0.9f),
                    topLeft = Offset(leftPad + barAreaW - grW, grY),
                    size = Size(grW, 1.5f),
                  )
                }
              }
              VisualizerMode.OFF -> {
                drawLine(
                  color = vis.gridDot,
                  start = Offset(4f, size.height * 0.5f),
                  end = Offset(size.width - 4f, size.height * 0.5f),
                  strokeWidth = 1f,
                )
              }
            }
          }
        },
  )
}

private fun DrawScope.drawVuChannelMeter(
  vis: VisualizerPalette,
  segColors: Array<Color>,
  rmsDb: Float,
  peakHoldDbtp: Float,
  yTop: Float,
  leftPad: Float,
  segW: Float,
  segGap: Float,
  rowH: Float,
  minDb: Float,
  isLeft: Boolean,
) {
  val lc = vis.oscilloscopePrimary.copy(alpha = 0.85f)
  if (isLeft) {
    drawLine(lc, Offset(2f, yTop + 1f), Offset(2f, yTop + rowH - 1f), 1.4f)
    drawLine(lc, Offset(2f, yTop + rowH - 1f), Offset(6.5f, yTop + rowH - 1f), 1.4f)
  } else {
    drawLine(lc, Offset(2f, yTop + 1f), Offset(2f, yTop + rowH - 1f), 1.4f)
    drawLine(lc, Offset(2f, yTop + 1f), Offset(6f, yTop + 1f), 1.4f)
    drawLine(lc, Offset(6f, yTop + 1f), Offset(6f, yTop + rowH * 0.5f), 1.4f)
    drawLine(lc, Offset(2f, yTop + rowH * 0.5f), Offset(6f, yTop + rowH * 0.5f), 1.4f)
    drawLine(lc, Offset(3.5f, yTop + rowH * 0.5f), Offset(6.5f, yTop + rowH - 1f), 1.4f)
  }

  val dimDotColor = vis.gridDot.copy(alpha = 0.45f)
  val rmsNorm = ((rmsDb - minDb) / (0f - minDb)).coerceIn(0f, 1f)
  val litSegs = (rmsNorm * VU_SEG_COUNT).roundToInt().coerceIn(0, VU_SEG_COUNT)
  for (s in 0 until VU_SEG_COUNT) {
    val sx = leftPad + s * (segW + segGap)
    val color = if (s < litSegs) segColors[s] else dimDotColor
    drawRect(color = color, topLeft = Offset(sx, yTop), size = Size(segW, rowH))
  }

  val holdNorm = ((peakHoldDbtp - minDb) / (0f - minDb)).coerceIn(0f, 1f)
  if (holdNorm > 0.02f) {
    val holdSeg = (holdNorm * (VU_SEG_COUNT - 1)).roundToInt().coerceIn(0, VU_SEG_COUNT - 1)
    val hx = leftPad + holdSeg * (segW + segGap)
    drawRect(color = vis.peakCap, topLeft = Offset(hx, yTop), size = Size(segW, rowH))
  }
}
