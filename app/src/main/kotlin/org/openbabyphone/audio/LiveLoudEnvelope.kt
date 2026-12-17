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
 * @property sustainDeltaDb rise above the sustained reference (dB) at which a continuous
 * sound settles. It sits below `fullDeltaDb`, so a sustained cry or fan stays visibly bright
 * instead of being learned away, while a louder sound on top of the fan still has headroom
 * to brighten further.
 * @property sustainTimeConstantMs time constant of the sustained-reference tracker.
 * @property initialBackgroundCeilingDbfs upper bound for the background taken from the first
 * frame. A stream that opens on a loud level with no quiet lead-in (connection during crying,
 * reconnect mid-cry) starts relative to this quiet ceiling instead of adopting the loud level
 * as its own reference, so the cue appears immediately. Provisional like the other dB values;
 * a permanently noisy room opens with a visible cue too (fail-loud).
 */
data class LiveLoudEnvelopeConfig(
    val backgroundGuardDb: Float = 3f,
    val backgroundTimeConstantMs: Long = 3_000L,
    val triggerDeltaDb: Float = 4f,
    val fullDeltaDb: Float = 12f,
    val attackTimeConstantMs: Long = 80L,
    val releaseTimeConstantMs: Long = 1_200L,
    val sustainDeltaDb: Float = 10f,
    val sustainTimeConstantMs: Long = 10_000L,
    val initialBackgroundCeilingDbfs: Float = -55f,
) {
    init {
        require(backgroundGuardDb > 0f) { "Background guard must be positive" }
        require(backgroundTimeConstantMs > 0L) { "Background time constant must be positive" }
        require(fullDeltaDb > triggerDeltaDb) { "Full delta must sit above the trigger delta" }
        require(attackTimeConstantMs > 0L) { "Attack time constant must be positive" }
        require(releaseTimeConstantMs > 0L) { "Release time constant must be positive" }
        require(sustainDeltaDb > triggerDeltaDb && sustainDeltaDb < fullDeltaDb) {
            "Sustain delta must sit between trigger and full delta"
        }
        require(sustainTimeConstantMs > 0L) { "Sustain time constant must be positive" }
        require(initialBackgroundCeilingDbfs > LiveLoudEnvelope.MIN_DBFS) {
            "Initial background ceiling must be above the minimum level"
        }
    }
}

/**
 * Pure Kotlin loudness envelope for the live cue on the listen screen.
 *
 * Input is the received, decoded PCM (20 ms frames at 8 kHz). Every frame is converted to
 * its absolute RMS level in dBFS, compared against a slowly tracked room background and a
 * slower sustained reference, and mapped through a fast-attack / slow-release envelope in
 * `[0, 1]`. There is no state machine, no sustain window and no cooldown: the envelope is
 * the only output and the UI renders it directly (adding a second smoothing step would
 * double the release).
 *
 * The detector is not thread-safe and holds no audio: only the background level, the
 * sustained reference and the envelope live in memory. Concealment frames must not be fed
 * to it.
 */
class LiveLoudEnvelope(
    private val config: LiveLoudEnvelopeConfig = LiveLoudEnvelopeConfig(),
) {
    private var backgroundDbfs: Float? = null
    private var sustainedReferenceDbfs: Float? = null
    private var lastTimestampMs: Long? = null

    /** Current envelope value in `[0, 1]`. */
    var envelope: Float = 0f
        private set

    /**
     * Tracked guarded room background in dBFS (the first frame capped by
     * [LiveLoudEnvelopeConfig.initialBackgroundCeilingDbfs] before any update). It never
     * follows a sustained loud sound above the guard.
     */
    val background: Float
        get() = backgroundDbfs ?: MIN_DBFS

    fun reset() {
        backgroundDbfs = null
        sustainedReferenceDbfs = null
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

        val backgroundNow = backgroundDbfs ?: run {
            // Do not adopt a loud opening frame as the room background: without a quieter
            // reference the stream would stay "Quiet" for as long as the sound lasts.
            val initial = minOf(level, config.initialBackgroundCeilingDbfs)
            backgroundDbfs = initial
            sustainedReferenceDbfs = initial
            initial
        }
        val deltaFromBackground = level - backgroundNow
        val updatedBackground = if (deltaFromBackground < config.backgroundGuardDb) {
            val alpha = 1f - exp(-dtMs.toFloat() / config.backgroundTimeConstantMs)
            backgroundNow + alpha * (level - backgroundNow)
        } else {
            backgroundNow
        }
        backgroundDbfs = updatedBackground

        // A sustained sound above the guard (fan, long cry) slowly raises a separate
        // reference so the cue keeps visible headroom for the next louder sound. The
        // reference stops `sustainDeltaDb` below the level, so the sustained sound stays
        // bright instead of being learned away as background.
        val sustainedNow = sustainedReferenceDbfs ?: updatedBackground
        val updatedSustained = if (level <= updatedBackground + config.backgroundGuardDb) {
            updatedBackground
        } else {
            val referenceTarget = level - config.sustainDeltaDb
            val alphaSustain = 1f - exp(-dtMs.toFloat() / config.sustainTimeConstantMs)
            val next = sustainedNow + alphaSustain * (referenceTarget - sustainedNow)
            next.coerceAtLeast(updatedBackground)
        }
        sustainedReferenceDbfs = updatedSustained

        val reference = maxOf(updatedBackground, updatedSustained)
        val delta = level - reference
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
