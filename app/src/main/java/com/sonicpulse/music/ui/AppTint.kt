package com.sonicpulse.music.ui

import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette

/**
 * The colours of the search tab, tab bar and players, all derived from one hue: the current cover's,
 * picked the same way the now-playing screen picks its accent. Maroon until something is loaded.
 */
object AppTint {

    data class Scheme(val hue: Float, val saturation: Float) {
        private fun tone(sat: Float, light: Float) =
            ColorUtils.HSLToColor(floatArrayOf(hue, (saturation * sat).coerceIn(0f, 1f), light))

        val background = tone(0.95f, 0.075f)
        val bar = tone(0.9f, 0.095f)
        val chip = tone(0.85f, 0.125f)
        val card = tone(0.85f, 0.155f)
        val pill = tone(0.75f, 0.32f)
        val strong = tone(1.1f, 0.69f)
        val strongLight = tone(1.1f, 0.78f)
        val accent = tone(1.15f, 0.74f)
        val onAccent = tone(1.2f, 0.18f)
        val text = tone(1.1f, 0.93f)
        val muted = tone(0.65f, 0.73f)
    }

    var scheme = Scheme(355f, 0.82f)
        private set

    /** Takes the cover's hue; returns false when that leaves the colours as they are. */
    fun update(palette: Palette): Boolean {
        val seed = palette.getLightVibrantColor(palette.getVibrantColor(palette.getDominantColor(0)))
        if (seed == 0) return false
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(seed, hsl)
        // Black-and-white covers stay grey instead of picking up a stray hue.
        val saturation = if (hsl[1] < 0.1f) hsl[1] else hsl[1].coerceIn(0.35f, 0.8f)
        val next = Scheme(hsl[0], saturation)
        if (next == scheme) return false
        scheme = next
        return true
    }
}
