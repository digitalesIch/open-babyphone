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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

class LiveLoudEnvelopeTest {
    private val frameSamples = AudioFrameTiming.FRAME_SAMPLES
    private val frameMs = AudioFrameTiming.FRAME_DURATION_MS.toLong()

    private val quietDbfs = -60f
    private val loudDbfs = -45f

    private fun sineFrame(dbfs: Float): ShortArray {
        val amplitude = LiveLoudEnvelope.FULL_SCALE * 10.0.pow(dbfs / 20.0) * kotlin.math.sqrt(2.0)
        return ShortArray(frameSamples) { index ->
            (amplitude * sin(2.0 * PI * 200.0 * index / AudioFrameTiming.SAMPLE_RATE_HZ))
                .roundToInt().toShort()
        }
    }

    private class Replay(private val envelope: LiveLoudEnvelope) {
        var now: Long = 0L
        var last: Float = 0f
            private set
        val values = mutableListOf<Float>()

        fun frame(dbfs: Float, samples: ShortArray? = null) {
            last = if (samples == null) {
                envelope.onDbfsFrame(dbfs, now)
            } else {
                envelope.onFrame(samples, 0, samples.size, now)
            }
            values += last
            now += AudioFrameTiming.FRAME_DURATION_MS.toLong()
        }

        fun frames(dbfs: Float, count: Int) = repeat(count) { frame(dbfs) }
        fun seconds(dbfs: Float, seconds: Int) = frames(dbfs, seconds * 1000 / AudioFrameTiming.FRAME_DURATION_MS)
    }

    @Test
    fun twoWhimpersThirtySecondsApartBothReachFullEnvelope() {
        val replay = Replay(LiveLoudEnvelope())
        replay.seconds(quietDbfs, 5)
        replay.seconds(loudDbfs, 1)
        val firstPeak = replay.values.max()
        replay.seconds(quietDbfs, 30)
        assertTrue("envelope must settle between whimpers, was " + replay.last, replay.last < 0.05f)
        replay.seconds(loudDbfs, 1)
        val secondPeak = replay.last

        assertEquals(1f, firstPeak, 0.05f)
        assertEquals(1f, secondPeak, 0.05f)
    }

    @Test
    fun envelopeReachesHalfWithinEightyMilliseconds() {
        val envelope = LiveLoudEnvelope()
        val replay = Replay(envelope)
        replay.seconds(quietDbfs, 2)
        repeat(4) { replay.frame(loudDbfs) }
        assertTrue("envelope should be at least half strength after 80 ms, was " + replay.last, replay.last >= 0.5f)
    }

    @Test
    fun steadyCryStaysBrightAndFadesAfterEnd() {
        val replay = Replay(LiveLoudEnvelope())
        replay.seconds(quietDbfs, 2)
        repeat(500) { replay.frame(loudDbfs) }
        val steadyValues = replay.values.takeLast(50)
        assertTrue("steady cry should stay bright", steadyValues.min() >= 0.95f)
        val backgroundAfterCry = replay.values.last()
        assertTrue(backgroundAfterCry >= 0.95f)

        repeat(50) { replay.frame(quietDbfs) }
        assertTrue("1 s after the end the envelope should be below 0.55, was " + replay.last, replay.last <= 0.55f)
        repeat(150) { replay.frame(quietDbfs) }
        assertTrue("4 s after the end the envelope should be below 0.06, was " + replay.last, replay.last <= 0.06f)
    }

    @Test
    fun rapidBurstsDoNotRippleMoreThanOneTenth() {
        val replay = Replay(LiveLoudEnvelope())
        replay.seconds(quietDbfs, 2)
        repeat(25) {
            replay.frames(loudDbfs, 2)
            replay.frames(quietDbfs, 4)
        }
        val lastSecond = replay.values.takeLast(50)
        val ripple = lastSecond.max() - lastSecond.min()
        assertTrue("ripple should stay below 0.10, was " + ripple, ripple < 0.10f)
    }

    @Test
    fun quietRoomStaysAtZero() {
        val replay = Replay(LiveLoudEnvelope())
        replay.seconds(quietDbfs, 60)
        assertEquals(0f, replay.values.max(), 0.0001f)
    }

    @Test
    fun streamStartingLoudWithoutQuietLeadInCuesPromptly() {
        val replay = Replay(LiveLoudEnvelope())
        replay.frames(loudDbfs, 10)
        assertTrue(
            "a loud stream from frame one must cue within 200 ms, was " + replay.last,
            replay.last >= 0.5f
        )
        replay.seconds(loudDbfs, 5)
        assertTrue(
            "the sustained cue must stay visible, was " + replay.last,
            replay.last >= 0.7f
        )
    }

    @Test
    fun reconnectDuringLoudSoundCuesAgain() {
        val envelope = LiveLoudEnvelope()
        val first = Replay(envelope)
        first.seconds(loudDbfs, 2)
        assertTrue("first connection must cue, was " + first.last, first.last >= 0.7f)

        // streamAudio() starts a fresh envelope on every connection.
        envelope.reset()
        val second = Replay(envelope)
        second.frames(loudDbfs, 10)
        assertTrue(
            "reconnect mid-cry must cue again within 200 ms, was " + second.last,
            second.last >= 0.5f
        )
        second.seconds(loudDbfs, 2)
        assertTrue("reconnected cue must stay visible, was " + second.last, second.last >= 0.7f)
    }

    @Test
    fun shortRustleStaysBelowQuarter() {
        val replay = Replay(LiveLoudEnvelope())
        replay.seconds(quietDbfs, 5)
        replay.frames(-54f, 3)
        assertTrue("a 60 ms rustle must stay below 0.25, was " + replay.values.max(), replay.values.max() < 0.25f)
    }

    @Test
    fun backgroundDoesNotFollowSustainedLoudSound() {
        val envelope = LiveLoudEnvelope()
        val replay = Replay(envelope)
        replay.seconds(quietDbfs, 5)
        replay.seconds(loudDbfs, 60)
        assertTrue("background must stay near the quiet floor, was " + envelope.background, envelope.background < -55f)
        assertTrue(
            "sustained cry must stay visibly bright instead of being learned as background, was " + replay.last,
            replay.last >= 0.70f
        )
    }

    @Test
    fun sustainedFanLeavesHeadroomForNextWhimper() {
        val fanDbfs = -48f
        val louderDbfs = -42f
        val replay = Replay(LiveLoudEnvelope())
        replay.seconds(quietDbfs, 5)
        replay.seconds(fanDbfs, 20)
        val fanBaseline = replay.last
        assertTrue(
            "a sustained fan must stay visible but leave headroom, was " + fanBaseline,
            fanBaseline in 0.60f..0.95f
        )

        replay.seconds(louderDbfs, 1)
        val whimperPeak = replay.values.takeLast(50).max()
        assertTrue(
            "a brief louder sound over the fan must stay visible (baseline $fanBaseline -> $whimperPeak)",
            whimperPeak - fanBaseline >= 0.15f
        )

        replay.seconds(fanDbfs, 5)
        assertTrue(
            "after the whimper the cue must return to the visible fan baseline, was " + replay.last,
            replay.last in 0.65f..0.90f
        )
    }

    @Test
    fun sustainedFanTwentyDbAboveQuietAlsoLeavesHeadroom() {
        val fanDbfs = -40f
        val louderDbfs = -36f
        val replay = Replay(LiveLoudEnvelope())
        replay.seconds(quietDbfs, 5)
        replay.seconds(fanDbfs, 40)
        val fanBaseline = replay.last
        assertTrue(
            "a loud sustained fan must stay visible below the maximum, was " + fanBaseline,
            fanBaseline in 0.60f..0.95f
        )
        replay.seconds(louderDbfs, 1)
        val whimperPeak = replay.values.takeLast(50).max()
        assertTrue(
            "a brief louder sound over the loud fan must stay visible (baseline $fanBaseline -> $whimperPeak)",
            whimperPeak - fanBaseline >= 0.15f
        )
    }

    @Test
    fun resetClearsState() {
        val envelope = LiveLoudEnvelope()
        val replay = Replay(envelope)
        replay.seconds(quietDbfs, 2)
        replay.seconds(loudDbfs, 1)
        envelope.reset()
        assertEquals(0f, envelope.envelope, 0.0001f)
        assertEquals(LiveLoudEnvelope.MIN_DBFS, envelope.background, 0.0001f)
    }

    @Test
    fun frameRmsDbfsMatchesFrameLevel() {
        val frame = sineFrame(-20f)
        val measured = LiveLoudEnvelope.frameRmsDbfs(frame, 0, frame.size)
        assertEquals(-20f, measured, 0.3f)
    }

    @Test
    fun onFrameAcceptsDecodedPcm() {
        val envelope = LiveLoudEnvelope()
        val replay = Replay(envelope)
        repeat(100) { replay.frame(quietDbfs, sineFrame(quietDbfs)) }
        repeat(50) { replay.frame(loudDbfs, sineFrame(loudDbfs)) }
        assertTrue("PCM path should reach full envelope, was " + replay.last, replay.last >= 0.9f)
    }
}
