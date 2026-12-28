package me.lsong.mytv.playback.media3

/** Detect a stopped renderer while the playback clock is still moving. */
internal class VideoFrameWatchdog {
    data class Sample(
        val elapsedMs: Long,
        val positionMs: Long,
        val rendered: Int,
        val queued: Int,
        val dropped: Int,
        val underfilledAtByteLimit: Boolean,
    )

    private var previous: Sample? = null
    private var missingSince: Sample? = null
    private var regularSamples = 0
    private var pressureSamples = 0
    private var reported = false

    fun reset() {
        previous = null
        missingSince = null
        regularSamples = 0
        pressureSamples = 0
        reported = false
    }

    /** A null sample marks an interval in which video was not expected to render. */
    fun sample(next: Sample?): Boolean {
        val last = previous
        if (next == null || (last != null && (next.elapsedMs - last.elapsedMs !in 1..3_000 ||
                next.positionMs < last.positionMs || next.rendered < last.rendered ||
                next.queued < last.queued || next.dropped < last.dropped))) {
            reset()
            previous = next
            return false
        }
        previous = next
        if (last == null || reported) return false
        val newFrames = next.rendered - last.rendered
        if (newFrames > 0) {
            regularSamples = if (newFrames >= 2) (regularSamples + 1).coerceAtMost(3) else 0
            missingSince = null
            pressureSamples = 0
            return false
        }
        if (regularSamples < 3) {
            regularSamples = 0
            return false
        }

        val start = missingSince ?: last.also { missingSince = it }
        pressureSamples = if (next.underfilledAtByteLimit) pressureSamples + 1 else 0
        val videoWork = next.queued - start.queued >= 12 || next.dropped - start.dropped >= 8
        reported = next.elapsedMs - start.elapsedMs >= 12_000 && next.positionMs - start.positionMs >= 4_000 &&
            (videoWork || pressureSamples >= 4)
        return reported
    }
}
