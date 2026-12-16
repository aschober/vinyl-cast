package tech.schober.vinylcast.sendspin.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TimestampTrackerTest {
    @Test fun nominalSpacingWithoutDrift() {
        val t = TimestampTracker(48000)
        val a = t.captureTimeMicros(0, 1_000_000)
        val b = t.captureTimeMicros(960, 1_020_000)
        assertEquals(1_000_000, a); assertEquals(1_020_000, b)
    }

    @Test fun followsClockDriftSmoothly() {
        // interface clock runs 100 ppm fast relative to the phone
        val t = TimestampTracker(48000)
        var maxStep = 0L; var prev = 0L
        var lastErr = 0L
        for (i in 0 until 50_000) {
            val frame = i * 960L
            val trueTime = 5_000_000 + (frame * 1_000_000 / 48000) * 9999 / 10000
            val ts = t.captureTimeMicros(frame, trueTime + (if (i % 2 == 0) 300 else -300)) // jittery measurement
            if (i > 0) maxStep = maxOf(maxStep, abs(ts - prev - 20_000))
            prev = ts; lastErr = ts - trueTime
        }
        assertTrue("tracks drift, err=$lastErr", abs(lastErr) < 1_000)
        assertTrue("no big jumps, step=$maxStep", maxStep < 100)
        assertEquals(0, t.corrections)
    }

    @Test fun reanchorsOnLargeJump() {
        val t = TimestampTracker(48000)
        t.captureTimeMicros(0, 0)
        val ts = t.captureTimeMicros(960, 520_000) // 500 ms gap (overrun)
        assertEquals(520_000, ts)
        assertEquals(1, t.corrections)
    }
}
