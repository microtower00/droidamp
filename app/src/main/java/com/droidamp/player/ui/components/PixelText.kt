package com.droidamp.player.ui.components

import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droidamp.player.skin.LocalDroidAmpSkin

@Composable
fun HardwareText(
  text: String,
  modifier: Modifier = Modifier,
  style: TextStyle? = null,
  color: Color? = null,
  uppercase: Boolean = true,
  maxLines: Int = 1,
) {
  val skin = LocalDroidAmpSkin.current
  Text(
    text = if (uppercase) text.uppercase() else text,
    style = style ?: skin.typography.microLabel,
    color = color ?: skin.chassis.labelText,
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
    modifier = modifier,
  )
}

@Composable
fun ScrollingMarqueeText(
  text: String,
  modifier: Modifier = Modifier,
  color: Color? = null,
  continuousScroll: Boolean = false,
) {
  val skin = LocalDroidAmpSkin.current
  val reducedMotion = LocalMotionLab.current.reducedMotion
  Text(
    text = text.uppercase(),
    style = skin.typography.vfdInfo,
    color = color ?: skin.vfd.phosphorPrimary,
    maxLines = 1,
    overflow = if (reducedMotion) TextOverflow.Ellipsis else TextOverflow.Clip,
    modifier =
      if (reducedMotion) {
        modifier
      } else {
        modifier
          .basicMarquee(
            iterations = Int.MAX_VALUE,
            velocity = 36.dpPerSecond(),
            spacing = MarqueeSpacing(28.dp),
          )
          .then(if (continuousScroll) Modifier.widthIn(min = 340.dp) else Modifier)
      },
  )
}

private fun Int.dpPerSecond() = androidx.compose.ui.unit.Dp(this.toFloat())
