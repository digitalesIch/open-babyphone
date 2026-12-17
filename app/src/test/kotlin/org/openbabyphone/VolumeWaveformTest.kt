package org.openbabyphone

import org.junit.Assert.assertEquals
import org.junit.Test

class VolumeWaveformTest {

    @Test
    fun `waveformSamples returns requested empty shape`() {
        assertEquals(5, waveformSamples(floatArrayOf(), 1.0f, 5).size)
        waveformSamples(floatArrayOf(), 1.0f, 5).forEach {
            assertEquals(0f, it, 0.001f)
        }
    }

    @Test
    fun `waveformSamples aligns a short history to the right`() {
        val result = waveformSamples(floatArrayOf(0.7f), 1.0f, 4)

        assertEquals(0f, result[0], 0.001f)
        assertEquals(0f, result[1], 0.001f)
        assertEquals(0f, result[2], 0.001f)
        assertEquals(kotlin.math.sqrt(0.7f), result[3], 0.001f)
    }

    @Test
    fun `waveformSamples keeps only the newest fixed window`() {
        val result = waveformSamples(floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f), 1.0f, 2, windowSize = 2)

        assertEquals(kotlin.math.sqrt(0.3f), result[0], 0.001f)
        assertEquals(kotlin.math.sqrt(0.4f), result[1], 0.001f)
    }

    @Test
    fun `waveformSamples combines bucket average and peak`() {
        val result = waveformSamples(floatArrayOf(0.04f, 0.36f), 1.0f, 1, windowSize = 2)

        val expectedPower = 0.2f * 0.7f + 0.36f * 0.3f
        assertEquals(kotlin.math.sqrt(expectedPower), result[0], 0.001f)
    }

    @Test
    fun `waveformSamples clamps normalized power`() {
        val result = waveformSamples(floatArrayOf(0.8f), 2.0f, 1)

        assertEquals(1f, result[0], 0.001f)
    }

    @Test
    fun `audioSignalState returns no recent audio when history is empty`() {
        assertEquals(
            AudioSignalState.NoRecentAudio,
            audioSignalState(0f, hasAudioHistory = false, 1000L, 2000L)
        )
    }

    @Test
    fun `audioSignalState returns no recent audio when frames are stale`() {
        assertEquals(
            AudioSignalState.NoRecentAudio,
            audioSignalState(0f, hasAudioHistory = true, 1000L, 4000L)
        )
    }

    @Test
    fun `audioSignalState returns quiet for fresh frames without a cue level`() {
        assertEquals(
            AudioSignalState.Quiet,
            audioSignalState(0f, hasAudioHistory = true, 1000L, 2000L)
        )
    }

    @Test
    fun `audioSignalState returns sound detected for a small cue level`() {
        assertEquals(
            AudioSignalState.SoundDetected,
            audioSignalState(0.21f, hasAudioHistory = true, 1000L, 2000L)
        )
    }

    @Test
    fun `audioSignalState returns loud sound from the loud cue level`() {
        assertEquals(
            AudioSignalState.LoudSound,
            audioSignalState(0.9f, hasAudioHistory = true, 1000L, 2000L)
        )
    }

    @Test
    fun `audioSignalState keeps loud sound latched until the release level`() {
        assertEquals(
            AudioSignalState.SoundDetected,
            audioSignalState(
                cueLevel = 0.25f,
                hasAudioHistory = true,
                lastAudioUpdateAtMillis = 1000L,
                nowMillis = 2000L,
                loudLatched = false
            )
        )
        assertEquals(
            AudioSignalState.LoudSound,
            audioSignalState(
                cueLevel = 0.25f,
                hasAudioHistory = true,
                lastAudioUpdateAtMillis = 1000L,
                nowMillis = 2000L,
                loudLatched = true
            )
        )
        assertEquals(
            AudioSignalState.SoundDetected,
            audioSignalState(
                cueLevel = 0.19f,
                hasAudioHistory = true,
                lastAudioUpdateAtMillis = 1000L,
                nowMillis = 2000L,
                loudLatched = true
            )
        )
    }

    @Test
    fun `audioSignalState never shows loud or quiet when audio is stale`() {
        assertEquals(
            AudioSignalState.NoRecentAudio,
            audioSignalState(
                cueLevel = 1f,
                hasAudioHistory = true,
                lastAudioUpdateAtMillis = 1000L,
                nowMillis = 4000L,
                loudLatched = true
            )
        )
    }
}
