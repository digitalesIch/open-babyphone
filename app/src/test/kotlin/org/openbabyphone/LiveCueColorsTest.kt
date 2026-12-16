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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Verifies the measured colour claims of the live loud-sound cue (#128):
 * text pairs at least 4.5:1, waveform and state surface at least 3:1, and the 8 Hz burst
 * ripple below the WCAG 2.3.1 general flash threshold of 0.10 relative luminance change.
 */
class LiveCueColorsTest {
    private val palettes = listOf(
        "dark" to DarkLiveCuePalette,
        "light" to LightLiveCuePalette
    )

    @Test
    fun textPairsMeetFourPointFiveToOne() {
        palettes.forEach { (name, palette) ->
            assertTrue("$name title on scrim", contrastRatio(palette.titleArgb, palette.scrimArgb) >= 4.5)
            assertTrue(
                "$name description on scrim",
                contrastRatio(palette.descriptionArgb, palette.scrimArgb) >= 4.5
            )
            assertTrue(
                "$name chip content on chip",
                contrastRatio(palette.chipContentArgb, palette.chipContainerArgb) >= 4.5
            )
            assertTrue(
                "$name no-audio title",
                contrastRatio(palette.noAudioTitleArgb, palette.noAudioSurfaceArgb) >= 4.5
            )
            assertTrue(
                "$name no-audio description",
                contrastRatio(palette.noAudioDescriptionArgb, palette.noAudioSurfaceArgb) >= 4.5
            )
            assertTrue(
                "$name no-audio chip content",
                contrastRatio(palette.noAudioChipContentArgb, palette.noAudioChipContainerArgb) >= 4.5
            )
        }
    }

    @Test
    fun waveformKeepsThreeToOneOverTheWholeEnvelopeRamp() {
        palettes.forEach { (name, palette) ->
            var ink = false
            var worst = Double.MAX_VALUE
            for (step in 0..200) {
                val level = step / 200f
                val surface = liveCueSurfaceArgb(palette, level, noAudio = false)
                ink = liveCueWaveformInk(srgbLuminance(surface), ink, palette)
                val contrast = contrastRatio(liveCueWaveformArgb(palette, ink), surface)
                if (contrast < worst) worst = contrast
            }
            assertTrue("$name waveform minimum contrast was $worst", worst >= 3.0)
        }
    }

    @Test
    fun waveformKeepsThreeToOneWhenTheEnvelopeFluttersAcrossTheSwitchBand() {
        // 8 Hz bursts and frame noise move the envelope back and forth around the switch.
        palettes.forEach { (name, palette) ->
            var ink = false
            val levels = mutableListOf<Float>()
            for (step in 0..100) levels += step / 100f
            for (level in levels + levels.reversed() + levels) {
                val surface = liveCueSurfaceArgb(palette, level, noAudio = false)
                ink = liveCueWaveformInk(srgbLuminance(surface), ink, palette)
                val contrast = contrastRatio(liveCueWaveformArgb(palette, ink), surface)
                assertTrue("$name waveform contrast dropped to $contrast at level $level", contrast >= 3.0)
            }
        }
    }

    @Test
    fun waveformHysteresisDoesNotFlipInsideTheSwitchBand() {
        val dark = DarkLiveCuePalette
        assertFalse(liveCueWaveformInk(0.17, wasInk = false, dark))
        assertTrue(liveCueWaveformInk(0.19, wasInk = false, dark))
        assertTrue(liveCueWaveformInk(0.16, wasInk = true, dark))
        assertFalse(liveCueWaveformInk(0.15, wasInk = true, dark))

        val light = LightLiveCuePalette
        assertFalse(liveCueWaveformInk(0.47, wasInk = false, light))
        assertTrue(liveCueWaveformInk(0.45, wasInk = false, light))
        assertTrue(liveCueWaveformInk(0.49, wasInk = true, light))
        assertFalse(liveCueWaveformInk(0.51, wasInk = true, light))
    }

    @Test
    fun alarmSurfaceMeetsThreeToOneAgainstPageCardAndRest() {
        assertTrue(contrastRatio(DarkLiveCuePalette.alarmArgb, NIGHT_PAGE_ARGB) >= 3.0)
        assertTrue(contrastRatio(DarkLiveCuePalette.alarmArgb, NIGHT_CARD_ARGB) >= 3.0)
        assertTrue(contrastRatio(DarkLiveCuePalette.alarmArgb, DarkLiveCuePalette.restArgb) >= 3.0)
        assertTrue(contrastRatio(LightLiveCuePalette.alarmArgb, DAY_PAGE_ARGB) >= 3.0)
        assertTrue(contrastRatio(LightLiveCuePalette.alarmArgb, DAY_CARD_ARGB) >= 3.0)
        assertTrue(contrastRatio(LightLiveCuePalette.alarmArgb, LightLiveCuePalette.restArgb) >= 3.0)
    }

    @Test
    fun noAudioStateHasItsOwnSurfaceAndNeverUsesTheRestOrAlarmColour() {
        palettes.forEach { (name, palette) ->
            assertTrue(name, palette.noAudioSurfaceArgb != palette.restArgb)
            assertTrue(name, palette.noAudioSurfaceArgb != palette.alarmArgb)
            assertTrue(
                "$name no-audio waveform",
                contrastRatio(palette.noAudioWaveformArgb, palette.noAudioSurfaceArgb) >= 3.0
            )
            assertEquals(
                palette.noAudioSurfaceArgb,
                liveCueSurfaceArgb(palette, 1f, noAudio = true)
            )
        }
    }

    @Test
    fun burstRippleStaysBelowTheGeneralFlashThreshold() {
        palettes.forEach { (name, palette) ->
            var worst = 0.0
            for (step in 0..500) {
                val level = step / 500f
                val low = srgbLuminance(liveCueSurfaceArgb(palette, level, noAudio = false))
                val high = srgbLuminance(
                    liveCueSurfaceArgb(palette, (level + 0.07f).coerceAtMost(1f), noAudio = false)
                )
                worst = maxOf(worst, abs(high - low))
            }
            assertTrue("$name burst ripple luminance change was $worst", worst < 0.10)
        }
    }

    @Test
    fun restAndAlarmDifferByALargeLuminanceStep() {
        val darkDelta = abs(
            srgbLuminance(DarkLiveCuePalette.alarmArgb) - srgbLuminance(DarkLiveCuePalette.restArgb)
        )
        val lightDelta = abs(
            srgbLuminance(LightLiveCuePalette.alarmArgb) - srgbLuminance(LightLiveCuePalette.restArgb)
        )
        assertTrue("dark delta was $darkDelta", darkDelta > 0.5)
        assertTrue("light delta was $lightDelta", lightDelta > 0.5)
    }

    @Test
    fun lerpSrgbInterpolatesChannelsAndClamps() {
        assertEquals(DarkLiveCuePalette.restArgb, liveCueSurfaceArgb(DarkLiveCuePalette, 0f, false))
        assertEquals(DarkLiveCuePalette.alarmArgb, liveCueSurfaceArgb(DarkLiveCuePalette, 1f, false))
        assertEquals(
            DarkLiveCuePalette.restArgb,
            liveCueSurfaceArgb(DarkLiveCuePalette, -1f, false)
        )
        assertEquals(
            DarkLiveCuePalette.alarmArgb,
            liveCueSurfaceArgb(DarkLiveCuePalette, 2f, false)
        )
        assertEquals(0xFF808080.toInt(), lerpSrgbArgb(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f))
        assertEquals(0xFF1A2235.toInt(), lerpSrgbArgb(0xFF1A2235.toInt(), 0xFFFFD27A.toInt(), 0f))
    }
}
