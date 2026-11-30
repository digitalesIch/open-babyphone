package org.openbabyphone.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbabyphone.AudioCodecDefines

class SenderTimestampClockTest {
    @Test
    fun `signed maximum boundary remains monotonic`() {
        val clock = SenderTimestampClock()

        assertEquals(0L, clock.frameAgeMillis(1_000L, Int.MAX_VALUE - 1))
        assertEquals(0L, clock.frameAgeMillis(1_002L, Int.MIN_VALUE))
        assertEquals(0L, clock.frameAgeMillis(1_003L, Int.MIN_VALUE + 1))
    }

    @Test
    fun `unsigned maximum wraps to zero without making frames stale`() {
        val clock = SenderTimestampClock()

        assertEquals(0L, clock.frameAgeMillis(5_000L, -2))
        assertEquals(0L, clock.frameAgeMillis(5_001L, -1))
        assertEquals(0L, clock.frameAgeMillis(5_002L, 0))
        assertEquals(0L, clock.frameAgeMillis(5_003L, 1))
    }

    @Test
    fun `receiver delay is measured across wrap`() {
        val clock = SenderTimestampClock()

        clock.frameAgeMillis(10_000L, -1)

        assertEquals(40L, clock.frameAgeMillis(10_041L, 0))
    }

    @Test
    fun `overnight clock skew preserves fresh audio and still rejects a delayed frame`() {
        val duration = 8 * 60 * 60 * 1_000
        for (ppm in listOf(10, -10)) {
            val clock = SenderTimestampClock()
            fun arrival(sent: Int) = 5_000L + sent + sent.toLong() * ppm / 1_000_000
            var oldest = 0L
            for (sent in 0 until duration step AudioFrameTiming.FRAME_DURATION_MS) {
                oldest = maxOf(oldest, clock.frameAgeMillis(arrival(sent), sent))
            }
            assertTrue("Punctual audio at $ppm ppm reached $oldest ms", oldest <= AudioCodecDefines.MAX_FRAME_AGE_MS)
            val delayed = clock.frameAgeMillis(arrival(duration) + 300, duration)
            assertTrue("A late frame at $ppm ppm looked only $delayed ms old", delayed > AudioCodecDefines.MAX_FRAME_AGE_MS)
        }
    }

    @Test
    fun `a persistently delayed stream does not become the new baseline`() {
        val clock = SenderTimestampClock()
        clock.frameAgeMillis(0L, 0)
        for (sent in 20..900_000 step AudioFrameTiming.FRAME_DURATION_MS) {
            assertTrue(clock.frameAgeMillis(sent + 300L, sent) > AudioCodecDefines.MAX_FRAME_AGE_MS)
        }
    }
}
