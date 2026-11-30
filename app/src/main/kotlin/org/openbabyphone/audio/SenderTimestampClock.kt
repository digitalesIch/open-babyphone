/*
 * This file is part of Open Babyphone.
 *
 * Open Babyphone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.openbabyphone.audio

import org.openbabyphone.AudioCodecDefines

/** Maps wrapping unsigned 32-bit sender milliseconds onto elapsed realtime. */
internal class SenderTimestampClock {
    private var initialized = false
    private var previousTimestamp = 0L
    private var senderElapsed = 0L
    private var receiverOrigin = 0L
    private var windowStart = 0L
    private var minimumAge = 0L

    fun frameAgeMillis(receiveTime: Long, timestampMs: Int): Long {
        val timestamp = timestampMs.toLong() and UINT_MASK
        if (!initialized) {
            initialized = true
            previousTimestamp = timestamp
            receiverOrigin = receiveTime
            return 0L
        }

        val delta = (timestamp - previousTimestamp) and UINT_MASK
        if (delta > MAX_FORWARD_DELTA) return receiveTime - (receiverOrigin + senderElapsed)
        senderElapsed += delta
        previousTimestamp = timestamp

        if (senderElapsed - windowStart >= WINDOW_MS) {
            // Track oscillator drift using the least-delayed frame of the last
            // window. A burst or a window containing only stale audio is not
            // evidence that the clocks changed.
            if (minimumAge <= AudioCodecDefines.MAX_FRAME_AGE_MS) {
                receiverOrigin += minimumAge.coerceIn(-MAX_ADJUSTMENT_MS, MAX_ADJUSTMENT_MS)
            }
            windowStart = senderElapsed
            minimumAge = Long.MAX_VALUE
        }
        val age = receiveTime - (receiverOrigin + senderElapsed)
        minimumAge = minOf(minimumAge, age)
        return age
    }

    private companion object {
        const val UINT_MASK = 0xffff_ffffL
        const val MAX_FORWARD_DELTA = 0x7fff_ffffL
        const val WINDOW_MS = 10_000L
        const val MAX_ADJUSTMENT_MS = 2L // At most 200 ppm, even after a long gap.
    }
}
