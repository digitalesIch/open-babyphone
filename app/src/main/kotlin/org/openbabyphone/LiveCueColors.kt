/*
 * This file is part of Open Babyphone.
 *
 * Open Babyphone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Open Babyphone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Open Babyphone.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.openbabyphone

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Measured colours for the live loud-sound cue on the Listen screen (#128).
 *
 * The large card surface is interpolated in sRGB between a dim rest colour and a bright
 * alarm colour. Title, chip and description always sit on a solid scrim equal to the rest
 * colour, so text never runs through the brightness ramp where neither light nor dark text
 * reaches 4.5:1. The waveform is drawn directly on the animated surface and switches
 * between an accent and an ink colour with luminance hysteresis, so it keeps at least 3:1
 * everywhere on the ramp.
 *
 * All constants below are verified by `LiveCueColorsTest`; the contrast table is
 * documented in the pull request and in `docs/adr/0001-loud-sound-offscreen-alert.md`.
 */
internal data class LiveCuePalette(
    val restArgb: Int,
    val alarmArgb: Int,
    val scrimArgb: Int,
    val titleArgb: Int,
    val descriptionArgb: Int,
    val chipContainerArgb: Int,
    val chipContentArgb: Int,
    val waveformAccentArgb: Int,
    val waveformInkArgb: Int,
    /** Dark theme: ink waveform on a bright surface. Light theme: ink waveform on a dark surface. */
    val inkOnHighLuminance: Boolean,
    val inkEnterLuminance: Double,
    val inkExitLuminance: Double,
    val noAudioSurfaceArgb: Int,
    val noAudioTitleArgb: Int,
    val noAudioDescriptionArgb: Int,
    val noAudioChipContainerArgb: Int,
    val noAudioChipContentArgb: Int,
    val noAudioWaveformArgb: Int,
)

internal val DarkLiveCuePalette = LiveCuePalette(
    restArgb = 0xFF1A2235.toInt(),
    alarmArgb = 0xFFFFD27A.toInt(),
    scrimArgb = 0xFF1A2235.toInt(),
    titleArgb = 0xFFF6F7FB.toInt(),
    descriptionArgb = 0xFFA5B2C8.toInt(),
    chipContainerArgb = 0xFF5FF2D2.toInt(),
    chipContentArgb = 0xFF080B12.toInt(),
    waveformAccentArgb = 0xFF5FF2D2.toInt(),
    waveformInkArgb = 0xFF1E1600.toInt(),
    inkOnHighLuminance = true,
    inkEnterLuminance = 0.18,
    inkExitLuminance = 0.155,
    noAudioSurfaceArgb = 0xFF141A28.toInt(),
    noAudioTitleArgb = 0xFFF6F7FB.toInt(),
    noAudioDescriptionArgb = 0xFFA5B2C8.toInt(),
    noAudioChipContainerArgb = 0xFF5FF2D2.toInt(),
    noAudioChipContentArgb = 0xFF080B12.toInt(),
    noAudioWaveformArgb = 0xFF5FF2D2.toInt(),
)

internal val LightLiveCuePalette = LiveCuePalette(
    restArgb = 0xFFE8ECF2.toInt(),
    alarmArgb = 0xFFB07817.toInt(),
    scrimArgb = 0xFFE8ECF2.toInt(),
    titleArgb = 0xFF101827.toInt(),
    descriptionArgb = 0xFF5A6A82.toInt(),
    chipContainerArgb = 0xFF006B5E.toInt(),
    chipContentArgb = 0xFFFFFFFF.toInt(),
    waveformAccentArgb = 0xFF006B5E.toInt(),
    waveformInkArgb = 0xFF1E1600.toInt(),
    inkOnHighLuminance = false,
    inkEnterLuminance = 0.46,
    inkExitLuminance = 0.50,
    noAudioSurfaceArgb = 0xFFD5DBE5.toInt(),
    noAudioTitleArgb = 0xFF101827.toInt(),
    noAudioDescriptionArgb = 0xFF4A596E.toInt(),
    noAudioChipContainerArgb = 0xFF006B5E.toInt(),
    noAudioChipContentArgb = 0xFFFFFFFF.toInt(),
    noAudioWaveformArgb = 0xFF006B5E.toInt(),
)

/** sRGB page and hero-card colours the palette is measured against (dark and light theme). */
internal const val NIGHT_PAGE_ARGB = 0xFF080B12.toInt()
internal const val NIGHT_CARD_ARGB = 0xFF101827.toInt()
internal const val DAY_PAGE_ARGB = 0xFFF6F7FB.toInt()
internal const val DAY_CARD_ARGB = 0xFFFFFFFF.toInt()

internal fun liveCueSurfaceArgb(palette: LiveCuePalette, level: Float, noAudio: Boolean): Int =
    if (noAudio) {
        palette.noAudioSurfaceArgb
    } else {
        lerpSrgbArgb(palette.restArgb, palette.alarmArgb, level)
    }

internal fun liveCueWaveformArgb(palette: LiveCuePalette, ink: Boolean): Int =
    if (ink) palette.waveformInkArgb else palette.waveformAccentArgb

/**
 * Luminance hysteresis for the waveform colour. Returns whether the ink waveform should be
 * used for a surface of [luminance]. [wasInk] is the previous choice, so the colour does not
 * flip back and forth inside the narrow band around the switch point.
 */
internal fun liveCueWaveformInk(
    luminance: Double,
    wasInk: Boolean,
    palette: LiveCuePalette,
): Boolean = if (palette.inkOnHighLuminance) {
    if (wasInk) luminance > palette.inkExitLuminance else luminance >= palette.inkEnterLuminance
} else {
    if (wasInk) luminance < palette.inkExitLuminance else luminance <= palette.inkEnterLuminance
}

/** Channel-wise sRGB interpolation of two opaque ARGB colours (not Oklab). */
internal fun lerpSrgbArgb(startArgb: Int, endArgb: Int, fraction: Float): Int {
    val fractionClamped = fraction.coerceIn(0f, 1f)
    val red = lerpChannel(startArgb, endArgb, 16, fractionClamped)
    val green = lerpChannel(startArgb, endArgb, 8, fractionClamped)
    val blue = lerpChannel(startArgb, endArgb, 0, fractionClamped)
    return (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
}

private fun lerpChannel(startArgb: Int, endArgb: Int, shift: Int, fraction: Float): Int {
    val start = (startArgb ushr shift) and 0xFF
    val end = (endArgb ushr shift) and 0xFF
    return (start + (end - start) * fraction).roundToInt().coerceIn(0, 255)
}

/** WCAG relative luminance of an opaque ARGB colour. */
internal fun srgbLuminance(argb: Int): Double {
    val red = linearizeChannel((argb ushr 16) and 0xFF)
    val green = linearizeChannel((argb ushr 8) and 0xFF)
    val blue = linearizeChannel(argb and 0xFF)
    return 0.2126 * red + 0.7152 * green + 0.0722 * blue
}

private fun linearizeChannel(channel: Int): Double {
    val srgb = channel / 255.0
    return if (srgb <= 0.04045) srgb / 12.92 else ((srgb + 0.055) / 1.055).pow(2.4)
}

/** WCAG contrast ratio between two opaque ARGB colours. */
internal fun contrastRatio(firstArgb: Int, secondArgb: Int): Double {
    val first = srgbLuminance(firstArgb)
    val second = srgbLuminance(secondArgb)
    return (max(first, second) + 0.05) / (min(first, second) + 0.05)
}
