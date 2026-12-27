package com.shadow.agent.ui

import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Edge-to-edge insets (v1.5.9, spec Section 17).
 *
 * MainActivity calls enableEdgeToEdge() and uses adjustResize.
 * Per-screen statusBarsPadding / navigationBarsPadding already
 * cover the system bars; this root modifier adds the two pieces
 * that were missing — display cutout (notch) and IME (keyboard)
 * — applied once at the root so every screen (Home, Study,
 * Settings, Onboarding, Splash) inherits them. Insets are
 * consumed for children, so nothing double-pads.
 */

/** Pure inset math, unit-tested without Compose. */
object InsetsLogic {

    data class Sides(
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0
    )

    /**
     * Combined padding = per-side max of system bars, display
     * cutout and IME. Bottom is max(nav bar, keyboard) so the
     * input bar rides above whichever is taller; top is
     * max(status bar, cutout) so a notch never overlaps headers.
     */
    fun combine(
        systemBars: Sides,
        displayCutout: Sides,
        ime: Sides
    ): Sides = Sides(
        left = maxOf(systemBars.left, displayCutout.left, ime.left),
        top = maxOf(systemBars.top, displayCutout.top, ime.top),
        right = maxOf(
            systemBars.right, displayCutout.right, ime.right
        ),
        bottom = maxOf(
            systemBars.bottom, displayCutout.bottom, ime.bottom
        )
    )

    /** Keyboard open when its bottom inset exceeds the nav bar. */
    fun imeVisible(navBarBottom: Int, imeBottom: Int): Boolean =
        imeBottom > navBarBottom
}

/**
 * Root edge-to-edge padding: display cutout + IME. Backgrounds
 * stay full-bleed when applied after Modifier.background.
 */
@Composable
fun Modifier.novaEdgeToEdgePadding(): Modifier =
    this.displayCutoutPadding().imePadding()
