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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class LoudSoundDetectorTest {
    private val triggerDbfs = -25f
    private val releaseDbfs = -30f
    private val config = LoudSoundConfig(
        triggerThresholdDbfs = triggerDbfs,
        releaseThresholdDbfs = releaseDbfs,
    )

    private val frameSamples = AudioFrameTiming.FRAME_SAMPLES
    private val frameMs = AudioFrameTiming.FRAME_DURATION_MS.toLong()

    // 100 frames of 20 ms are exactly the 2 s sustain window from ADR 0001.
    private val sustainFrames = 100

    private inner class Replay(private val detector: LoudSoundDetector, startMs: Long = 0L) {
        var now: Long = startMs
            private set
        val results = mutableListOf<LoudSoundFrameResult>()

        fun frame(samples: ShortArray, timestampMs: Long? = null): LoudSoundFrameResult {
            val timestamp = timestampMs ?: now
            now = timestamp + frameMs
            val result = detector.onFrame(samples, timestamp)
            results += result
            return result
        }

        fun dbfsFrame(
            dbfs: Float,
            timestampMs: Long? = null,
            samples: Int = frameSamples,
        ): LoudSoundFrameResult {
            val timestamp = timestampMs ?: now
            now = timestamp + frameMs
            val result = detector.onDbfsFrame(timestamp, dbfs, samples)
            results += result
            return result
        }

        fun loudFrames(count: Int, dbfs: Double = -14.0) {
            repeat(count) { frame(frameAtDbfs(dbfs)) }
        }

        fun quietFrames(count: Int) {
            repeat(count) { frame(quietFrame()) }
        }

        fun alertCount(): Int = results.count { it.alertTriggered }
    }

    private fun quietFrame(): ShortArray = ShortArray(frameSamples)

    private fun frameAtDbfs(dbfs: Double): ShortArray {
        val amplitude = amplitudeForDbfs(dbfs)
        return ShortArray(frameSamples) { index ->
            (amplitude * sin(2.0 * PI * 400.0 * index / AudioFrameTiming.SAMPLE_RATE_HZ))
                .roundToInt()
                .toShort()
        }
    }

    private fun amplitudeForDbfs(dbfs: Double): Int =
        (32_768.0 * sqrt(2.0) * 10.0.pow(dbfs / 20.0)).roundToInt().coerceIn(0, 32_767)

    // --- configuration -------------------------------------------------------

    @Test
    fun `config requires thresholds without defaults and a valid hysteresis band`() {
        assertThrows(IllegalArgumentException::class.java) {
            LoudSoundConfig(triggerThresholdDbfs = -25f, releaseThresholdDbfs = -25f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LoudSoundConfig(triggerThresholdDbfs = -25f, releaseThresholdDbfs = -20f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LoudSoundConfig(triggerThresholdDbfs = 0.5f, releaseThresholdDbfs = -30f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LoudSoundConfig(triggerThresholdDbfs = Float.NaN, releaseThresholdDbfs = -30f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LoudSoundConfig(triggerThresholdDbfs = -25f, releaseThresholdDbfs = -30f, sustainMs = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LoudSoundConfig(triggerThresholdDbfs = -25f, releaseThresholdDbfs = -30f, cooldownMs = -1L)
        }
    }

    @Test
    fun `config keeps the ADR sustain and cooldown defaults`() {
        assertEquals(2_000L, config.sustainMs)
        assertEquals(30_000L, config.cooldownMs)
    }

    // --- absolute frame level in dBFS ---------------------------------------

    @Test
    fun `frame level is absolute rms in dbfs`() {
        assertEquals(LoudSoundDetector.MIN_DBFS, LoudSoundDetector.frameRmsDbfs(quietFrame()), 0.0f)
        assertEquals(LoudSoundDetector.MIN_DBFS, LoudSoundDetector.frameRmsDbfs(ShortArray(0)), 0.0f)

        val fullScale = ShortArray(frameSamples) { Short.MIN_VALUE }
        assertEquals(0f, LoudSoundDetector.frameRmsDbfs(fullScale), 0.001f)

        val level = LoudSoundDetector.frameRmsDbfs(frameAtDbfs(-20.0))
        assertEquals(-20f, level, 0.1f)
    }

    @Test
    fun `frame level ignores earlier loud frames and stays absolute`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(sustainFrames)
        val quiet = replay.frame(quietFrame())

        assertEquals(LoudSoundDetector.MIN_DBFS, quiet.frameDbfs, 0.0f)
    }

    @Test
    fun `frame level respects offset and length`() {
        val buffer = ShortArray(frameSamples * 2)
        val loud = frameAtDbfs(-14.0)
        loud.copyInto(buffer, frameSamples)

        val tailLevel = LoudSoundDetector.frameRmsDbfs(buffer, frameSamples, frameSamples)
        assertEquals(-14f, tailLevel, 0.1f)

        val headLevel = LoudSoundDetector.frameRmsDbfs(buffer, 0, frameSamples)
        assertEquals(LoudSoundDetector.MIN_DBFS, headLevel, 0.0f)
    }

    @Test
    fun `onFrame honours offset and length of a decoded buffer`() {
        val detector = LoudSoundDetector(config)
        val buffer = ShortArray(FrameCodec.MAX_G711_AUDIO_SIZE)
        frameAtDbfs(-14.0).copyInto(buffer, 0)

        var result: LoudSoundFrameResult? = null
        for (index in 0 until sustainFrames) {
            result = detector.onFrame(buffer, 0, frameSamples, index * frameMs)
        }

        assertEquals(LoudSoundState.ALERTED, result!!.state)
        assertTrue(result.alertTriggered)
    }

    @Test
    fun `onFrame rejects out-of-range slices`() {
        val detector = LoudSoundDetector(config)
        assertThrows(IllegalArgumentException::class.java) {
            detector.onFrame(ShortArray(10), 0, 11, 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            detector.onFrame(ShortArray(10), -1, 5, 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            detector.onFrame(ShortArray(10), 0, 0, 0L)
        }
    }

    // --- sustain window ------------------------------------------------------

    @Test
    fun `two seconds of loud sound alerts once on the completing frame`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(sustainFrames - 1)
        assertEquals(0, replay.alertCount())
        assertEquals(LoudSoundState.LOUD, detector.state)

        val alertFrame = replay.frame(frameAtDbfs(-14.0))
        assertTrue(alertFrame.alertTriggered)
        assertEquals(LoudSoundState.ALERTED, alertFrame.state)
        assertTrue(alertFrame.conditionActive)
        assertFalse(alertFrame.conditionEnded)
        assertEquals((sustainFrames - 1) * frameMs, replay.now - frameMs)

        val afterAlert = replay.frame(frameAtDbfs(-14.0))
        assertFalse(afterAlert.alertTriggered)
        assertEquals(LoudSoundState.COOLDOWN, afterAlert.state)
        assertEquals(1, replay.alertCount())
    }

    @Test
    fun `short loud burst below two seconds does not alert and restarts the sustain`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(99)
        assertEquals(0, replay.alertCount())
        assertEquals(LoudSoundState.LOUD, detector.state)

        val resetFrame = replay.frame(quietFrame())
        assertEquals(LoudSoundState.IDLE, resetFrame.state)
        assertTrue(resetFrame.conditionEnded)

        replay.loudFrames(99)
        assertEquals(0, replay.alertCount())
        assertEquals(LoudSoundState.LOUD, detector.state)

        val alertFrame = replay.frame(frameAtDbfs(-14.0))
        assertTrue(alertFrame.alertTriggered)
    }

    @Test
    fun `single frame below release aborts a running sustain`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(50)
        val dropped = replay.frame(quietFrame())
        assertEquals(LoudSoundState.IDLE, dropped.state)
        assertFalse(dropped.conditionActive)
        assertTrue(dropped.conditionEnded)

        replay.loudFrames(50)
        assertEquals(0, replay.alertCount())
        assertEquals(LoudSoundState.LOUD, detector.state)
    }

    @Test
    fun `one large frame covering the sustain window alerts immediately`() {
        val detector = LoudSoundDetector(config)
        val longFrame = ShortArray(AudioFrameTiming.SAMPLE_RATE_HZ * 2) { index ->
            if (index % 2 == 0) Short.MIN_VALUE else Short.MAX_VALUE
        }

        val result = detector.onFrame(longFrame, 0L)

        assertTrue(result.alertTriggered)
        assertEquals(LoudSoundState.ALERTED, result.state)
    }

    // --- hysteresis ----------------------------------------------------------

    @Test
    fun `level between release and trigger never starts a loud run`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        repeat(sustainFrames * 2) { replay.frame(frameAtDbfs(-27.5)) }

        assertEquals(0, replay.alertCount())
        assertTrue(replay.results.none { it.conditionActive })
        assertEquals(LoudSoundState.IDLE, detector.state)
    }

    @Test
    fun `hysteresis band keeps an ongoing loud run alive`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(50)
        repeat(20) { replay.frame(frameAtDbfs(-27.5)) }
        assertEquals(LoudSoundState.LOUD, detector.state)

        replay.loudFrames(29)
        assertEquals(0, replay.alertCount())
        assertEquals(LoudSoundState.LOUD, detector.state)

        val alertFrame = replay.frame(frameAtDbfs(-27.5))
        assertTrue(alertFrame.alertTriggered)
        assertEquals(LoudSoundState.ALERTED, alertFrame.state)
    }

    @Test
    fun `frame exactly at trigger starts a run and frame exactly at release continues it`() {
        val detector = LoudSoundDetector(config)

        val belowTrigger = detector.onDbfsFrame(0L, Math.nextDown(triggerDbfs), frameSamples)
        assertEquals(LoudSoundState.IDLE, belowTrigger.state)

        var result = detector.onDbfsFrame(frameMs, triggerDbfs, frameSamples)
        assertEquals(LoudSoundState.LOUD, result.state)

        repeat(sustainFrames - 2) { index ->
            result = detector.onDbfsFrame(
                timestampMs = frameMs * (index + 2),
                frameDbfs = triggerDbfs,
                frameSamples = frameSamples,
            )
        }
        assertEquals(LoudSoundState.LOUD, result.state)

        result = detector.onDbfsFrame(
            timestampMs = frameMs * sustainFrames,
            frameDbfs = releaseDbfs,
            frameSamples = frameSamples,
        )
        assertTrue(result.alertTriggered)
        assertEquals(LoudSoundState.ALERTED, result.state)
    }

    @Test
    fun `frame just below release aborts a running sustain`() {
        val detector = LoudSoundDetector(config)

        repeat(sustainFrames - 1) { index ->
            detector.onDbfsFrame(frameMs * index, triggerDbfs, frameSamples)
        }
        val dropped = detector.onDbfsFrame(
            frameMs * (sustainFrames - 1),
            Math.nextDown(releaseDbfs),
            frameSamples,
        )

        assertEquals(LoudSoundState.IDLE, dropped.state)
        assertFalse(dropped.alertTriggered)
        assertTrue(dropped.conditionEnded)
    }

    // --- cooldown and re-arming ---------------------------------------------

    @Test
    fun `continuous loud sound never re-alerts and waits for release after cooldown`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(sustainFrames)
        val alertTime = (sustainFrames - 1) * frameMs
        assertTrue(replay.results.last().alertTriggered)

        // Keep the level loud well past the 30 s cooldown and past another 2 s window.
        repeat(2_000) { replay.frame(frameAtDbfs(-14.0)) }

        assertEquals(1, replay.alertCount())
        assertEquals(LoudSoundState.WAITING_FOR_RELEASE, detector.state)

        val rearmed = replay.frame(quietFrame())
        assertEquals(LoudSoundState.IDLE, rearmed.state)
        assertTrue(rearmed.conditionEnded)

        replay.loudFrames(sustainFrames - 1)
        assertEquals(1, replay.alertCount())
        val secondAlert = replay.frame(frameAtDbfs(-14.0))
        assertTrue(secondAlert.alertTriggered)
        assertEquals(2, replay.alertCount())

        // The second alert happened at least one cooldown after the first.
        val secondAlertTime = replay.now - frameMs
        assertTrue(secondAlertTime >= alertTime + config.cooldownMs)
    }

    @Test
    fun `second loud event inside the cooldown does not alert`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(sustainFrames)
        assertEquals(1, replay.alertCount())

        replay.quietFrames(1)
        replay.loudFrames(sustainFrames)

        assertEquals(1, replay.alertCount())
        assertEquals(LoudSoundState.COOLDOWN, detector.state)
    }

    @Test
    fun `cooldown ends at thirty seconds and needs a frame below release afterwards`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(sustainFrames)
        assertTrue(replay.results.last().alertTriggered)
        val alertTime = (sustainFrames - 1) * frameMs

        replay.frame(quietFrame(), timestampMs = alertTime + frameMs)

        val justBefore = replay.dbfsFrame(triggerDbfs, timestampMs = alertTime + config.cooldownMs - 1L)
        assertEquals(LoudSoundState.COOLDOWN, justBefore.state)

        val atCooldownEnd = replay.dbfsFrame(triggerDbfs, timestampMs = alertTime + config.cooldownMs)
        assertEquals(LoudSoundState.WAITING_FOR_RELEASE, atCooldownEnd.state)
        assertFalse(atCooldownEnd.alertTriggered)

        val quiet = replay.frame(quietFrame(), timestampMs = alertTime + config.cooldownMs + frameMs)
        assertEquals(LoudSoundState.IDLE, quiet.state)
    }

    @Test
    fun `cooldown expiring while quiet re-arms on the next quiet frame`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(sustainFrames)
        val alertTime = (sustainFrames - 1) * frameMs

        // Quiet throughout the cooldown: condition ends, state stays COOLDOWN until 30 s.
        val firstQuiet = replay.frame(quietFrame(), timestampMs = alertTime + frameMs)
        assertTrue(firstQuiet.conditionEnded)
        assertEquals(LoudSoundState.COOLDOWN, firstQuiet.state)

        val atCooldownEnd = replay.frame(quietFrame(), timestampMs = alertTime + config.cooldownMs)
        assertEquals(LoudSoundState.IDLE, atCooldownEnd.state)

        replay.loudFrames(sustainFrames)
        assertEquals(2, replay.alertCount())
    }

    @Test
    fun `reset clears the cooldown and condition for a new session`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(sustainFrames)
        assertEquals(1, replay.alertCount())
        assertEquals(LoudSoundState.ALERTED, detector.state)

        detector.reset()
        assertEquals(LoudSoundState.IDLE, detector.state)

        replay.loudFrames(sustainFrames)
        assertEquals(2, replay.alertCount())
        assertEquals(LoudSoundState.ALERTED, detector.state)
    }

    // --- notification condition lifecycle ------------------------------------

    @Test
    fun `condition ends once when the level drops below release`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(sustainFrames)
        assertTrue(replay.results.last().conditionActive)

        val quiet = replay.frame(quietFrame())
        assertFalse(quiet.conditionActive)
        assertTrue(quiet.conditionEnded)
        assertEquals(LoudSoundState.COOLDOWN, quiet.state)

        val nextQuiet = replay.frame(quietFrame())
        assertFalse(nextQuiet.conditionActive)
        assertFalse(nextQuiet.conditionEnded)
    }

    @Test
    fun `condition ending is reported even when sustain was not reached`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        replay.loudFrames(10)
        assertTrue(replay.results.last().conditionActive)

        val quiet = replay.frame(quietFrame())

        assertFalse(quiet.alertTriggered)
        assertFalse(quiet.conditionActive)
        assertTrue(quiet.conditionEnded)
        assertEquals(LoudSoundState.IDLE, quiet.state)
    }

    // --- replay fixtures -----------------------------------------------------

    @Test
    fun `replay fixture with quiet background and one loud sine burst alerts once`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        // 5 s quiet background at -80 dBFS, 2.5 s loud sine at -12 dBFS, 5 s quiet again.
        repeat(250) { replay.frame(frameAtDbfs(-80.0)) }
        assertEquals(0, replay.alertCount())

        repeat(125) { replay.frame(frameAtDbfs(-12.0)) }
        repeat(250) { replay.frame(frameAtDbfs(-80.0)) }

        assertEquals(1, replay.alertCount())
        val alertIndex = replay.results.indexOfFirst { it.alertTriggered }
        assertEquals(250 + sustainFrames - 1, alertIndex)
        assertEquals(LoudSoundState.COOLDOWN, detector.state)

        // The quiet background after the burst ended the loud condition.
        val burstEnd = 250 + 125
        assertTrue(replay.results[burstEnd].conditionEnded)
        assertFalse(replay.results[burstEnd].conditionActive)
    }

    @Test
    fun `replay fixture with a quiet burst below the threshold does not alert`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        repeat(250) { replay.frame(frameAtDbfs(-80.0)) }
        repeat(250) { replay.frame(frameAtDbfs(-40.0)) }

        assertEquals(0, replay.alertCount())
        assertTrue(replay.results.none { it.conditionActive })
        assertEquals(LoudSoundState.IDLE, detector.state)
    }

    @Test
    fun `replay fixture with two separated bursts alerts once per burst`() {
        val detector = LoudSoundDetector(config)
        val replay = Replay(detector)

        repeat(100) { replay.frame(frameAtDbfs(-80.0)) }
        repeat(125) { replay.frame(frameAtDbfs(-12.0)) }
        repeat(1_600) { replay.frame(frameAtDbfs(-80.0)) }
        repeat(125) { replay.frame(frameAtDbfs(-12.0)) }
        repeat(100) { replay.frame(frameAtDbfs(-80.0)) }

        assertEquals(2, replay.alertCount())
        val alertIndexes = replay.results.withIndex()
            .filter { it.value.alertTriggered }
            .map { it.index }
        assertTrue(alertIndexes[1] - alertIndexes[0] > 1_600)
    }

    @Test
    fun `concealment gaps without real frames do not advance the sustain window`() {
        val detector = LoudSoundDetector(config)
        var timestamp = 0L
        fun loudAtCurrentTimestamp(): LoudSoundFrameResult {
            val result = detector.onFrame(frameAtDbfs(-14.0), timestamp)
            timestamp += frameMs
            return result
        }

        repeat(50) { assertFalse(loudAtCurrentTimestamp().alertTriggered) }
        // One second of missing (concealed) audio: no frames are fed to the detector.
        timestamp += 1_000L
        repeat(49) { assertFalse(loudAtCurrentTimestamp().alertTriggered) }

        // 50 + 49 real loud frames were fed; the 100th real frame completes 2 s of audio.
        val alertFrame = loudAtCurrentTimestamp()

        assertTrue(alertFrame.alertTriggered)
        assertEquals(2_980L, timestamp - frameMs)
    }

    @Test
    fun `decoded G711 frames from the wire path can trigger the detector`() {
        val codec = G711UCodec()
        val detector = LoudSoundDetector(config)
        val ulaw = ByteArray(frameSamples)
        val decoded = ShortArray(frameSamples)
        val pcm = frameAtDbfs(-12.0)

        var result: LoudSoundFrameResult? = null
        for (index in 0 until sustainFrames) {
            codec.encode(pcm, pcm.size, ulaw, 0)
            codec.decode(decoded, ulaw, ulaw.size, 0)
            result = detector.onFrame(decoded, index * frameMs)
        }

        assertEquals(LoudSoundState.ALERTED, result!!.state)
        assertTrue(result.alertTriggered)
        // G.711 u-law attenuates a 400 Hz tone at 8 kHz; the detector reports the decoded level.
        assertEquals(LoudSoundDetector.frameRmsDbfs(decoded), result.frameDbfs, 0.0f)
        assertTrue(result.frameDbfs > triggerDbfs)
    }
}
