/*
 * This file is part of Open Babyphone.
 *
 * Open Babyphone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.openbabyphone.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoudSoundAlertThresholdsTest {
    @Test
    fun `switches stay disabled while no thresholds are measured`() {
        assertFalse(LoudSoundAlertThresholds.switchesEnabled(null))
        assertFalse(LoudSoundAlertThresholds.switchesEnabled())
    }

    @Test
    fun `switches become available once thresholds exist`() {
        val config = LoudSoundConfig(
            triggerThresholdDbfs = -20f,
            releaseThresholdDbfs = -30f
        )

        assertTrue(LoudSoundAlertThresholds.switchesEnabled(config))
    }
}
