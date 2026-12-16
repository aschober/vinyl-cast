package tech.schober.vinylcast.sendspin.audio

import kotlin.math.abs

/**
 * Maps capture frame positions to server-clock time.
 *
 * Nominal time for frame N is `anchor + N / sampleRate`. Because the audio interface's crystal and the
 * phone's monotonic clock drift apart, the anchor is slowly slewed toward hardware capture timestamps
 * (AudioRecord.getTimestamp). Large jumps (overruns, glitches) re-anchor immediately.
 */
class TimestampTracker(
    private val sampleRate: Int,
    private val slewDivisor: Long = 64,
    private val reanchorThresholdMicros: Long = 40_000,
) {
    private var anchorMicros: Long? = null
    var corrections = 0; private set

    /** Nominal capture time of [framePosition] given an (optional) measured time for it. */
    fun captureTimeMicros(framePosition: Long, measuredMicros: Long?): Long {
        val anchor = anchorMicros
        if (anchor == null) {
            val start = (measuredMicros ?: 0L) - framePosition * 1_000_000L / sampleRate
            anchorMicros = start
            return start + framePosition * 1_000_000L / sampleRate
        }
        var nominal = anchor + framePosition * 1_000_000L / sampleRate
        if (measuredMicros != null) {
            val err = measuredMicros - nominal
            if (abs(err) > reanchorThresholdMicros) {
                anchorMicros = anchor + err
                corrections++
            } else {
                anchorMicros = anchor + err / slewDivisor
            }
            nominal = anchorMicros!! + framePosition * 1_000_000L / sampleRate
        }
        return nominal
    }

    fun reset() { anchorMicros = null }
}
