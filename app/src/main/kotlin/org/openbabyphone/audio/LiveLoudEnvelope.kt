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
package org.openbabyphone.audio

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Tuning of the live loud-sound cue on the visible Listen screen (#128).
 *
 * The live cue must react to a brief rise above the room background without a sustain
 * window or a cooldown (those belong to optional off-screen alerts only). The defaults
 * are provisional start values; they are meant to be calibrated from real recordings.
 *
 * @property backgroundGuardDb how far (dB) a frame may sit above the tracked background
 * before the background tracker stops following it. Keeps a sustained cry bright instead
 * of letting the background drift up to it.
 * @property backgroundTimeConstantMs time constant of the background tracker.
 * @property triggerDeltaDb rise above background (dB) at which the cue starts to show.
 * @property fullDeltaDb rise above background (dB) at which the cue reaches full strength.
 * @property attackTimeConstantMs envelope attack time constant (fast rise).
 * @property releaseTimeConstantMs envelope release time constant (slow fade to rest).
 */
data class LiveLoudEnvelopeConfig(
    val backgroundGuardDb: Float = 3f,
    val backgroundTimeConstantMs: Long = 3_000L,
    val triggerDeltaDb: Float = 4f,
    val fullDeltaDb: Float = 12f,
    val attackTimeConstantMs: Long = 80L,
    val releaseTimeConstantMs: Long = 1_200L,
) {
    init {
        require(backgroundGuardDb > 0f) { "Background guard must be positive" }
        require(backgroundTimeConstantMs > 0L) { "Background time constant must be positive" }
        require(fullDeltaDb > triggerDeltaDb) { "Full delta must sit above the trigger delta" }
        require(attackTimeConstantMs > 0L) { "Attack time constant must be positive" }
        require(releaseTimeConstantMs > 0L) { "Release time constant must be positive" }
    }
}

/**
 * Pure Kotlin loudness envelope for the live cue on the listen screen.
 *
 * Input is the received, decoded PCM (20 ms frames at 8 kHz). Every frame is converted to
 * its absolute RMS level in dBFS, compared against a slowly tracked room background, and
 * mapped through a fast-attack / slow-release envelope in `[0, 1]`. There is no state
 * machine, no sustain window and no cooldown: the envelope is the only output and the UI
 * renders it directly (adding a second smoothing step would double the release).
 *
 * The detector is not thread-safe and holds no audio: only the background level and the
 * envelope live in memory. Concealment frames must not be fed to it.
 */
class LiveLoudEnvelope(
    private val config: LiveLoudEnvelopeConfig = LiveLoudEnvelopeConfig(),
) {
    private var backgroundDbfs: Float? = null
    private var lastTimestampMs: Long? = null

    /** Current envelope value in `[0, 1]`. */
    var envelope: Float = 0f
        private set

    /** Tracked room background in dBFS (the session's first frame before any update). */
    val background: Float
        get() = backgroundDbfs ?: MIN_DBFS

    fun reset() {
        backgroundDbfs = null
        lastTimestampMs = null
        envelope = 0f
    }

    /** Feeds one decoded PCM frame and returns the new envelope value. */
    fun onFrame(
        samples: ShortArray,
        offset: Int,
        length: Int,
        timestampMs: Long,
    ): Float {
        require(offset >= 0 && length > 0 && offset <= samples.size - length) {
            "Audio data range is outside the array"
        }
        return onDbfsFrame(
            frameDbfs = frameRmsDbfs(samples, offset, length),
            timestampMs = timestampMs,
        )
    }

    /** Feeds a precomputed frame level in dBFS; used by replay tests. */
    fun onDbfsFrame(frameDbfs: Float, timestampMs: Long): Float {
        val level = frameDbfs.coerceAtLeast(MIN_DBFS)
        val dtMs = lastTimestampMs
            ?.let { (timestampMs - it).coerceIn(1L, MAX_DT_MS) }
            ?: AudioFrameTiming.FRAME_DURATION_MS.toLong()
        lastTimestampMs = timestampMs

        val backgroundNow = backgroundDbfs ?: level.also { backgroundDbfs = it }
        val delta = level - backgroundNow
        if (delta < config.backgroundGuardDb) {
            val alpha = 1f - exp(-dtMs.toFloat() / config.backgroundTimeConstantMs)
            backgroundDbfs = backgroundNow + alpha * (level - backgroundNow)
        }

        val target = ((delta - config.triggerDeltaDb) /
            (config.fullDeltaDb - config.triggerDeltaDb)).coerceIn(0f, 1f)
        val tau = if (target > envelope) {
            config.attackTimeConstantMs
        } else {
            config.releaseTimeConstantMs
        }
        envelope += (1f - exp(-dtMs.toFloat() / tau)) * (target - envelope)
        return envelope
    }

    companion object {
        const val MIN_DBFS = -80f
        const val FULL_SCALE = 32768f
        private const val MAX_DT_MS = 200L

        /** Absolute RMS level of a PCM16 frame in dBFS (0 dBFS = 32768). */
        fun frameRmsDbfs(
            samples: ShortArray,
            offset: Int = 0,
            length: Int = samples.size - offset,
        ): Float {
            require(offset >= 0 && length > 0 && offset <= samples.size - length) {
                "Audio data range is outside the array"
            }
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
