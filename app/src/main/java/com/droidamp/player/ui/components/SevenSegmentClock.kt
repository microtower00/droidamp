package com.droidamp.player.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.droidamp.player.domain.model.TimeDisplayMode
import com.droidamp.player.skin.LocalDroidAmpSkin

/**
 * Classic 7-segment phosphor green VFD clock (`-MM:SS`) rendered on Canvas
 * with dim unlit ghost segments for authentic hardware depth.
 */
@Composable
fun SevenSegmentClock(
  positionMs: Long,
  durationMs: Long,
  displayMode: TimeDisplayMode,
  onToggleMode: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val skin = LocalDroidAmpSkin.current
  val droidHaptics = rememberDroidAmpHaptics()
  val shownMs =
    when (displayMode) {
      TimeDisplayMode.ELAPSED -> positionMs.coerceAtLeast(0L)
      TimeDisplayMode.REMAINING -> (durationMs - positionMs).coerceAtLeast(0L)
    }
  val totalSeconds = (shownMs / 1000L).toInt()
  val minutes = (totalSeconds / 60).coerceIn(0, 99)
  val seconds = totalSeconds % 60
  val isRemaining = displayMode == TimeDisplayMode.REMAINING
  val formatted =
    remember(minutes, seconds, isRemaining) {
      buildString(6) {
        if (isRemaining) append('-')
        if (minutes < 10) append('0')
        append(minutes)
        append(':')
        if (seconds < 10) append('0')
        append(seconds)
      }
    }
  val segmentPath = remember { Path() }

  Canvas(
    modifier =
      modifier
        .width(96.dp)
        .height(30.dp)
        .semantics { contentDescription = "Track timer $formatted" }
        .clickable(role = Role.Button) {
          droidHaptics.performSwitchClick()
          onToggleMode()
        },
  ) {
    val digitSprites = skin.sprites.clockDigits
    if (digitSprites.size >= 10) {
      val h = size.height
      val padY = h * 0.10f
      val digitH = (h - padY * 2f).toInt().coerceAtLeast(1)
      val digitW = ((digitH * 9f) / 13f).toInt().coerceAtLeast(1)
      val gap = (digitW * 0.14f).toInt().coerceAtLeast(1)
      val colonW = (digitW * 0.34f).toInt().coerceAtLeast(3)
      val totalW = digitW * 5 + colonW + gap * 5
      var x = ((size.width - totalW) * 0.5f).toInt().coerceAtLeast(0)
      val topY = padY.toInt()

      // Optional minus/blank slot
      val signSprite =
        if (isRemaining && digitSprites.size >= 12) {
          digitSprites[11]
        } else if (digitSprites.size >= 11) {
          digitSprites[10]
        } else {
          null
        }
      if (signSprite != null) {
        drawImage(
          image = signSprite,
          dstOffset = IntOffset(x, topY),
          dstSize = IntSize(digitW, digitH),
          filterQuality = FilterQuality.None,
        )
      }
      x += digitW + gap

      drawImage(digitSprites[minutes / 10], dstOffset = IntOffset(x, topY), dstSize = IntSize(digitW, digitH), filterQuality = FilterQuality.None)
      x += digitW + gap
      drawImage(digitSprites[minutes % 10], dstOffset = IntOffset(x, topY), dstSize = IntSize(digitW, digitH), filterQuality = FilterQuality.None)
      x += digitW + gap

      val dotRadius = (digitH * 0.08f).coerceAtLeast(1.8f)
      val colonX = x + colonW * 0.5f
      drawCircle(skin.vfd.phosphorPrimary, radius = dotRadius, center = Offset(colonX, padY + digitH * 0.30f))
      drawCircle(skin.vfd.phosphorPrimary, radius = dotRadius, center = Offset(colonX, padY + digitH * 0.70f))
      x += colonW + gap

      drawImage(digitSprites[seconds / 10], dstOffset = IntOffset(x, topY), dstSize = IntSize(digitW, digitH), filterQuality = FilterQuality.None)
      x += digitW + gap
      drawImage(digitSprites[seconds % 10], dstOffset = IntOffset(x, topY), dstSize = IntSize(digitW, digitH), filterQuality = FilterQuality.None)
      return@Canvas
    }

    val activeColor = skin.vfd.phosphorPrimary
    val unlitColor = skin.vfd.segmentUnlit
    val h = size.height
    val padY = h * 0.10f
    val digitH = h - padY * 2f
    val digitW = digitH * 0.54f
    val stroke = (digitH * 0.135f).coerceAtLeast(2f)
    val minusW = digitW * 0.45f
    val colonW = digitW * 0.32f
    val gap = digitW * 0.20f

    var x = 2f
    // Minus sign slot (lit only in REMAINING mode)
    drawHorizontalSegment(
      path = segmentPath,
      left = x,
      centerY = padY + digitH * 0.5f,
      length = minusW,
      thickness = stroke,
      color = if (isRemaining) activeColor else unlitColor,
    )
    x += minusW + gap * 0.8f

    drawSevenSegmentDigit(segmentPath, minutes / 10, x, padY, digitW, digitH, stroke, activeColor, unlitColor)
    x += digitW + gap
    drawSevenSegmentDigit(segmentPath, minutes % 10, x, padY, digitW, digitH, stroke, activeColor, unlitColor)
    x += digitW + gap * 0.6f

    // Colon dots
    val dotRadius = stroke * 0.52f
    val colonX = x + colonW * 0.5f
    drawCircle(activeColor, radius = dotRadius, center = Offset(colonX, padY + digitH * 0.30f))
    drawCircle(activeColor, radius = dotRadius, center = Offset(colonX, padY + digitH * 0.70f))
    x += colonW + gap * 0.6f

    drawSevenSegmentDigit(segmentPath, seconds / 10, x, padY, digitW, digitH, stroke, activeColor, unlitColor)
    x += digitW + gap
    drawSevenSegmentDigit(segmentPath, seconds % 10, x, padY, digitW, digitH, stroke, activeColor, unlitColor)
  }
}

private val DIGIT_MASKS =
  intArrayOf(
    0b0111111, // 0: a,b,c,d,e,f
    0b0000110, // 1: b,c
    0b1011011, // 2: a,b,d,e,g
    0b1001111, // 3: a,b,c,d,g
    0b1100110, // 4: b,c,f,g
    0b1101101, // 5: a,c,d,f,g
    0b1111101, // 6: a,c,d,e,f,g
    0b0000111, // 7: a,b,c
    0b1111111, // 8: all
    0b1101111, // 9: a,b,c,d,f,g
  )

private fun DrawScope.drawSevenSegmentDigit(
  path: Path,
  digit: Int,
  left: Float,
  top: Float,
  width: Float,
  height: Float,
  thickness: Float,
  onColor: Color,
  offColor: Color,
) {
  val mask = DIGIT_MASKS[digit.coerceIn(0, 9)]
  val halfH = height * 0.5f
  val inset = thickness * 0.55f

  // a (top)
  drawHorizontalSegment(path, left + inset, top + thickness * 0.5f, width - inset * 2f, thickness, if (mask and 0x01 != 0) onColor else offColor)
  // b (top-right)
  drawVerticalSegment(path, left + width - thickness * 0.5f, top + inset, halfH - inset * 1.4f, thickness, if (mask and 0x02 != 0) onColor else offColor)
  // c (bottom-right)
  drawVerticalSegment(path, left + width - thickness * 0.5f, top + halfH + inset * 0.4f, halfH - inset * 1.4f, thickness, if (mask and 0x04 != 0) onColor else offColor)
  // d (bottom)
  drawHorizontalSegment(path, left + inset, top + height - thickness * 0.5f, width - inset * 2f, thickness, if (mask and 0x08 != 0) onColor else offColor)
  // e (bottom-left)
  drawVerticalSegment(path, left + thickness * 0.5f, top + halfH + inset * 0.4f, halfH - inset * 1.4f, thickness, if (mask and 0x10 != 0) onColor else offColor)
  // f (top-left)
  drawVerticalSegment(path, left + thickness * 0.5f, top + inset, halfH - inset * 1.4f, thickness, if (mask and 0x20 != 0) onColor else offColor)
  // g (middle)
  drawHorizontalSegment(path, left + inset, top + halfH, width - inset * 2f, thickness, if (mask and 0x40 != 0) onColor else offColor)
}

private fun DrawScope.drawHorizontalSegment(
  path: Path,
  left: Float,
  centerY: Float,
  length: Float,
  thickness: Float,
  color: Color,
) {
  val halfT = thickness * 0.5f
  val tip = halfT * 0.9f
  path.rewind()
  path.moveTo(left, centerY)
  path.lineTo(left + tip, centerY - halfT)
  path.lineTo(left + length - tip, centerY - halfT)
  path.lineTo(left + length, centerY)
  path.lineTo(left + length - tip, centerY + halfT)
  path.lineTo(left + tip, centerY + halfT)
  path.close()
  drawPath(path, color = color)
}

private fun DrawScope.drawVerticalSegment(
  path: Path,
  centerX: Float,
  top: Float,
  length: Float,
  thickness: Float,
  color: Color,
) {
  val halfT = thickness * 0.5f
  val tip = halfT * 0.9f
  path.rewind()
  path.moveTo(centerX, top)
  path.lineTo(centerX + halfT, top + tip)
  path.lineTo(centerX + halfT, top + length - tip)
  path.lineTo(centerX, top + length)
  path.lineTo(centerX - halfT, top + length - tip)
  path.lineTo(centerX - halfT, top + tip)
  path.close()
  drawPath(path, color = color)
}
