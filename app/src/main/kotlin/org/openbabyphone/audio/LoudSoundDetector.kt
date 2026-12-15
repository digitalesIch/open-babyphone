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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Open Babyphone. If not, see <http://www.gnu.org/licenses/>.
 */
package org.openbabyphone.audio

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Thresholds for the off-screen loud-sound alert described in ADR 0001.
 *
 * Both dBFS thresholds are mandatory on purpose: the ADR leaves the start values to the
 * real-device measurement series (#128-3) and forbids guessing them. Until that series
 * provides values, callers must pass explicit numbers and the feature stays opt-in off.
 *
 * @property triggerThresholdDbfs frame level at or above which a loud run starts.
 * @property releaseThresholdDbfs level below which a running loud condition ends and the
 * detector becomes armed again; must sit below [triggerThresholdDbfs] (hysteresis band).
 * @property sustainMs how long the level must stay loud before an alert is emitted.
 * @property cooldownMs minimum time after an alert before the detector can re-arm.
 */
data class LoudSoundConfig(
    val triggerThresholdDbfs: Float,
    val releaseThresholdDbfs: Float,
    val sustainMs: Long = 2_000L,
    val cooldownMs: Long = 30_000L,
) {
    init {
        require(triggerThresholdDbfs.isFinite()) { "Trigger threshold must be finite" }
        require(releaseThresholdDbfs.isFinite()) { "Release threshold must be finite" }
        require(triggerThresholdDbfs <= 0f) {
            "Trigger threshold cannot exceed full scale (0 dBFS)"
        }
        require(releaseThresholdDbfs < triggerThresholdDbfs) {
            "Release threshold must sit below the trigger threshold"
        }
        require(sustainMs > 0L) { "Sustain duration must be positive" }
        require(cooldownMs >= 0L) { "Cooldown duration must not be negative" }
    }
}

/**
 * States of the loud-sound detector.
 *
 * `IDLE -> LOUD -> ALERTED -> COOLDOWN -> WAITING_FOR_RELEASE -> IDLE` (ADR 0001).
 * `ALERTED` is reported on the frame that completes the sustain window; later frames
 * report `COOLDOWN`. Re-arming requires the cooldown to have elapsed *and* a frame
 * below the release threshold, so a continuously loud event never alerts twice.
 */
enum class LoudSoundState {
    IDLE,
    LOUD,
    ALERTED,
    COOLDOWN,
    WAITING_FOR_RELEASE,
}

/**
 * Outcome of feeding one decoded frame to [LoudSoundDetector].
 *
 * @property frameDbfs absolute RMS level of the frame in dBFS, clamped at
 * [LoudSoundDetector.MIN_DBFS].
 * @property alertTriggered true on exactly one frame: the one that completes the sustain
 * window. Post the alert notification when this is true.
 * @property conditionActive true while the loud condition holds (from the triggering frame
 * until the level drops below the release threshold).
 * @property conditionEnded true on the frame where the loud condition stops; clear the
 * alert notification when this is true.
 */
data class LoudSoundFrameResult(
    val state: LoudSoundState,
    val frameDbfs: Float,
    val alertTriggered: Boolean,
    val conditionActive: Boolean,
    val conditionEnded: Boolean,
)

/**
 * Pure Kotlin loud-sound detector for the parent device (ADR 0001).
 *
 * Input is the received, decoded PCM (what the playback loop actually hears); the detector
 * computes the absolute frame RMS level in dBFS itself, independent of the relative
 * `VolumeStatistics` / `rollingLoudness` indicator used by the listen screen. Concealment
 * frames must not be fed to the detector, so they never contribute to the sustain window.
 *
 * The sustain window accumulates decoded sample time (160 samples = 20 ms at 8 kHz, so
 * 100 frames = 2 s); frame timestamps drive the cooldown clock. State is held in memory
 * only, no Android dependencies. The detector is not thread-safe: call it from the
 * playback thread and call [reset] when the listen session ends.
 */
class LoudSoundDetector(private val config: LoudSoundConfig) {
    private var currentState = LoudSoundState.IDLE
    private var loudSamples = 0L
    private var cooldownStartMs = 0L
    private var conditionActive = false

    private val sustainSamples: Long =
        config.sustainMs * AudioFrameTiming.SAMPLE_RATE_HZ / 1_000L

    val state: LoudSoundState
        get() = currentState

    fun reset() {
        currentState = LoudSoundState.IDLE
        loudSamples = 0L
        cooldownStartMs = 0L
        conditionActive = false
    }

    fun onFrame(samples: ShortArray, timestampMs: Long): LoudSoundFrameResult =
        onFrame(samples, 0, samples.size, timestampMs)

    /**
     * Feeds a decoded PCM frame starting at [offset] with [length] samples.
     */
    fun onFrame(
        samples: ShortArray,
        offset: Int,
        length: Int,
        timestampMs: Long,
    ): LoudSoundFrameResult {
        require(offset >= 0 && length > 0 && offset <= samples.size - length) {
            "Audio data range is outside the array"
        }
        return onDbfsFrame(
            timestampMs = timestampMs,
            frameDbfs = frameRmsDbfs(samples, offset, length),
            frameSamples = length,
        )
    }

    /**
     * Feeds an already computed frame level. Exposed for replay fixtures defined directly
     * in dBFS; [frameSamples] is the decoded sample count of the frame and advances the
     * sustain window.
     */
    fun onDbfsFrame(
        timestampMs: Long,
        frameDbfs: Float,
        frameSamples: Int,
    ): LoudSoundFrameResult {
        require(frameSamples >= 0) { "Frame sample count must not be negative" }
        require(!frameDbfs.isNaN()) { "Frame level must be a number" }
        val wasConditionActive = conditionActive
        var alertTriggered = false

        when (currentState) {
            LoudSoundState.IDLE -> {
                if (frameDbfs >= config.triggerThresholdDbfs) {
                    loudSamples = frameSamples.toLong()
                    if (loudSamples >= sustainSamples) {
                        startAlert(timestampMs)
                        alertTriggered = true
                    } else {
                        currentState = LoudSoundState.LOUD
                    }
                }
            }

            LoudSoundState.LOUD -> {
                if (frameDbfs < config.releaseThresholdDbfs) {
                    currentState = LoudSoundState.IDLE
                    loudSamples = 0L
                } else {
                    loudSamples += frameSamples.toLong()
                    if (loudSamples >= sustainSamples) {
                        startAlert(timestampMs)
                        alertTriggered = true
                    }
                }
            }

            LoudSoundState.ALERTED,
            LoudSoundState.COOLDOWN -> {
                currentState = LoudSoundState.COOLDOWN
                if (cooledDown(timestampMs)) {
                    currentState = if (frameDbfs < config.releaseThresholdDbfs) {
                        LoudSoundState.IDLE
                    } else {
                        LoudSoundState.WAITING_FOR_RELEASE
                    }
                }
            }

            LoudSoundState.WAITING_FOR_RELEASE -> {
                if (frameDbfs < config.releaseThresholdDbfs) {
                    currentState = LoudSoundState.IDLE
                }
            }
        }

        conditionActive = currentState != LoudSoundState.IDLE &&
            frameDbfs >= config.releaseThresholdDbfs
        return LoudSoundFrameResult(
            state = currentState,
            frameDbfs = frameDbfs,
            alertTriggered = alertTriggered,
            conditionActive = conditionActive,
            conditionEnded = wasConditionActive && !conditionActive,
        )
    }

    private fun startAlert(timestampMs: Long) {
        currentState = LoudSoundState.ALERTED
        loudSamples = 0L
        cooldownStartMs = timestampMs
    }

    private fun cooledDown(timestampMs: Long): Boolean =
        timestampMs - cooldownStartMs >= config.cooldownMs

    companion object {
        /** RMS level reported for digital silence; also the lower clamp for dBFS values. */
        const val MIN_DBFS: Float = -120f

        private const val FULL_SCALE = 32_768.0

        /**
         * Absolute RMS level of a PCM frame in dBFS, relative to 16-bit full scale.
         * Digital silence (or an empty range) yields [MIN_DBFS].
         */
        fun frameRmsDbfs(
            samples: ShortArray,
            offset: Int = 0,
            length: Int = samples.size - offset,
        ): Float {
            require(offset >= 0 && length >= 0 && offset <= samples.size - length) {
                "Audio data range is outside the array"
            }
            if (length == 0) return MIN_DBFS
            var sum = 0.0
            val end = offset + length
            for (index in offset until end) {
                val sample = samples[index].toDouble()
                sum += sample * sample
            }
            val rms = sqrt(sum / length)
            if (rms <= 0.0) return MIN_DBFS
            val dbfs = 20.0 * log10(rms / FULL_SCALE)
            return dbfs.coerceAtLeast(MIN_DBFS.toDouble()).toFloat()
        }
    }
}
