/*
 * This file is part of Open Babyphone.
 *
 * Open Babyphone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.openbabyphone.audio

/**
 * Measured loud-sound thresholds for the opt-in off-screen alert (ADR 0001).
 *
 * ADR 0001 forbids guessing the thresholds: mic gain and vendor DSP differ per device,
 * so dBFS values are not transferable. Issue #128-3 (measurement series) supplies the
 * measured trigger and release levels. Until then [current] returns null, the detector
 * is not constructed, and no alert channel is armed for anyone — exactly as decided
 * in the ADR ("the feature is shipped but the alert channel is not armed for anyone").
 */
object LoudSoundAlertThresholds {
    fun current(): LoudSoundConfig? = null
}
