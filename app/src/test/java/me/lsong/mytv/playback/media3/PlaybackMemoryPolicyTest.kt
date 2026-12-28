package me.lsong.mytv.playback.media3

import me.lsong.mytv.app.needsSmallPlaybackBuffer
import org.junit.Assert.*
import org.junit.Test

class PlaybackMemoryPolicyTest {
    @Test fun usesBothManagedHeapAndPhysicalRamForPlaybackTier() {
        val gib = 1024L * 1024 * 1024
        assertTrue(needsSmallPlaybackBuffer(false,160,gib))
        assertTrue(needsSmallPlaybackBuffer(false,160,2 * gib))
        assertTrue(needsSmallPlaybackBuffer(false,256,gib))
        assertTrue(needsSmallPlaybackBuffer(true,256,2 * gib))
        assertFalse(needsSmallPlaybackBuffer(false,192,2 * gib))
        assertFalse(needsSmallPlaybackBuffer(false,0,0))
    }

    @Test fun budgetsLeaveHeadroomForAnInFlightLoad() {
        val compact = PlaybackBufferBudget(constrained = true,heapMiB = 160)
        val typical = PlaybackBufferBudget(constrained = false,heapMiB = 256)
        assertTrue(compact.targetBytes(live = true) < compact.targetBytes(live = false))
        assertTrue(typical.targetBytes(live = true) < typical.targetBytes(live = false))
        assertTrue(compact.targetBytes(live = false) < compact.emergencyBytes)
        assertTrue(compact.emergencyBytes < typical.emergencyBytes)
        val smallHeap = PlaybackBufferBudget(constrained = true,heapMiB = 48)
        assertEquals(24 * 1024 * 1024,smallHeap.emergencyBytes)
        assertEquals(16 * 1024 * 1024,smallHeap.targetBytes(live = true))
        assertTrue(smallHeap.targetBytes(live = false) in (16 * 1024 * 1024 + 1) until smallHeap.emergencyBytes)
    }

    private fun frame(second: Int, rendered: Int = second * 25, queued: Int = second * 25,
        pressure: Boolean = false, positionMs: Long = second * 1000L) =
        VideoFrameWatchdog.Sample(second * 1000L,positionMs,rendered,queued,0,pressure)

    private fun VideoFrameWatchdog.establishCadence() {
        for (second in 0..3) assertFalse(sample(frame(second)))
    }

    @Test fun detectsVideoStallWithAdvancingPlaybackAndDecoderInput() {
        val watchdog = VideoFrameWatchdog()
        watchdog.establishCadence()
        for (second in 4..14) assertFalse(watchdog.sample(frame(second,rendered = 75)))
        assertTrue(watchdog.sample(frame(15,rendered = 75)))
        assertFalse(watchdog.sample(frame(16,rendered = 75)))
    }

    @Test fun sustainedUnderfilledBytePressureAlsoCorroboratesVideoStall() {
        val watchdog = VideoFrameWatchdog()
        watchdog.establishCadence()
        for (second in 4..14) assertFalse(watchdog.sample(frame(second,75,75,pressure = second >= 12)))
        assertTrue(watchdog.sample(frame(15,75,75,pressure = true)))
    }

    @Test fun normalStaticSparseAndStarvedVideoDoNotTriggerRecovery() {
        val watchdog = VideoFrameWatchdog()
        for (second in 0..25) assertFalse(watchdog.sample(frame(second)))
        watchdog.reset()
        for (second in 0..25) assertFalse(watchdog.sample(frame(second,rendered = second / 6)))
        watchdog.reset()
        watchdog.establishCadence()
        for (second in 4..25) assertFalse(watchdog.sample(frame(second,75,75,pressure = false)))
    }

    @Test fun inactiveIntervalsAndDiscontinuitiesRequireNewEvidence() {
        val watchdog = VideoFrameWatchdog()
        // Pause, invalid surface, background, rebuffer and audio-only periods provide no sample.
        watchdog.establishCadence()
        for (second in 4..13) assertFalse(watchdog.sample(frame(second,75)))
        assertFalse(watchdog.sample(null))
        for (second in 14..30) assertFalse(watchdog.sample(frame(second,75)))
        watchdog.reset()
        watchdog.establishCadence()
        for (second in 4..13) assertFalse(watchdog.sample(frame(second,75)))
        assertFalse(watchdog.sample(frame(14,75,positionMs = 500)))
        for (second in 15..30) assertFalse(watchdog.sample(frame(second,75)))
        watchdog.reset()
        watchdog.establishCadence()
        assertFalse(watchdog.sample(frame(4,rendered = 0,queued = 0)))
        assertFalse(watchdog.sample(frame(10,rendered = 0,queued = 0)))
    }
}
