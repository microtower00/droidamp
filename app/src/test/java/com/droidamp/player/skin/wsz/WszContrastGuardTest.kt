package com.droidamp.player.skin.wsz

import androidx.compose.ui.graphics.Color
import com.droidamp.player.skin.ClassicDroidAmpSkin
import org.junit.Assert.assertTrue
import org.junit.Test

class WszContrastGuardTest {

  @Test
  fun classicDroidAmpSkinRequiresZeroAdjustments() {
    val result =
      WszContrastGuard.apply(
        chassis = ClassicDroidAmpSkin.chassis,
        bevel = ClassicDroidAmpSkin.bevel,
        vfd = ClassicDroidAmpSkin.vfd,
        playlist = ClassicDroidAmpSkin.playlist,
        enabled = true,
      )
    assertTrue(
      "Expected Classic skin to pass with zero adjustments, got ${result.adjustedTokens}",
      result.adjustedTokens.isEmpty(),
    )
  }

  @Test
  fun guardsAllSevenSecondaryAndPressedTokensForLowContrastSkins() {
    val lowContrastResult =
      WszContrastGuard.apply(
        chassis =
          ClassicDroidAmpSkin.chassis.copy(
            panelSurfaceAlt = Color(0xFFBAC4D2),
            labelMuted = Color(0xFF2B313F),
          ),
        bevel =
          ClassicDroidAmpSkin.bevel.copy(
            buttonFacePressed = Color(0xFFD4E0D4),
          ),
        vfd =
          ClassicDroidAmpSkin.vfd.copy(
            phosphorDim = Color(0xFF0A100C),
            ledAmber = Color(0xFF282E38),
          ),
        playlist =
          ClassicDroidAmpSkin.playlist.copy(
            folderAccentText = Color(0xFF0A0D0B),
            indexNumberText = Color(0xFF0B0E0C),
          ),
        enabled = true,
      )

    val expectedTokens =
      listOf(
        "chassis.panelSurfaceAlt",
        "chassis.labelMuted",
        "bevel.buttonFacePressed",
        "vfd.phosphorDim",
        "vfd.ledAmber",
        "playlist.folderAccentText",
        "playlist.indexNumberText",
      )
    for (token in expectedTokens) {
      assertTrue("Missing guarded token $token in ${lowContrastResult.adjustedTokens}", token in lowContrastResult.adjustedTokens)
    }

    assertTrue(
      WszContrastGuard.contrastRatio(lowContrastResult.vfd.phosphorDim, lowContrastResult.vfd.wellBackground) >=
        WszContrastGuard.MIN_CHROME_CONTRAST,
    )
    assertTrue(
      WszContrastGuard.contrastRatio(lowContrastResult.chassis.labelMuted, lowContrastResult.chassis.panelSurface) >=
        WszContrastGuard.MIN_CHROME_CONTRAST,
    )
    assertTrue(
      WszContrastGuard.contrastRatio(lowContrastResult.vfd.ledAmber, lowContrastResult.vfd.wellBackground) >=
        WszContrastGuard.MIN_CHROME_CONTRAST,
    )
    assertTrue(
      WszContrastGuard.contrastRatio(lowContrastResult.vfd.ledAmber, lowContrastResult.chassis.panelSurface) >=
        WszContrastGuard.MIN_CHROME_CONTRAST,
    )
    assertTrue(
      WszContrastGuard.contrastRatio(lowContrastResult.playlist.folderAccentText, lowContrastResult.playlist.normalBackground) >=
        WszContrastGuard.MIN_BUTTON_BREADCRUMB_CONTRAST,
    )
    assertTrue(
      WszContrastGuard.contrastRatio(lowContrastResult.playlist.indexNumberText, lowContrastResult.playlist.normalBackground) >=
        WszContrastGuard.MIN_CHROME_CONTRAST,
    )
    assertTrue(
      WszContrastGuard.contrastRatio(lowContrastResult.bevel.buttonTextActive, lowContrastResult.bevel.buttonFacePressed) >=
        WszContrastGuard.MIN_BUTTON_BREADCRUMB_CONTRAST,
    )
    assertTrue(
      WszContrastGuard.contrastRatio(lowContrastResult.chassis.labelText, lowContrastResult.chassis.panelSurfaceAlt) >=
        WszContrastGuard.MIN_CHROME_CONTRAST,
    )
  }
}
