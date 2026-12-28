package me.lsong.mytv.playback.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocation
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException

internal class PlaybackBufferBudget(val constrained: Boolean, heapMiB: Int) {
    private val emergencyMiB = minOf(if (constrained) 40 else 64,(heapMiB / 2).coerceAtLeast(1))
    val emergencyBytes = emergencyMiB * MIB

    fun targetBytes(live: Boolean): Int {
        val nominalMiB = when {
            constrained && live -> 24
            constrained || live -> 32
            else -> 40
        }
        val headroomMiB = if (live) emergencyMiB * 2 / 3 else emergencyMiB * 4 / 5
        return minOf(nominalMiB * MIB,headroomMiB.coerceAtLeast(1) * MIB)
    }

    private companion object { const val MIB = 1024 * 1024 }
}

internal class PlaybackBufferLimitExceeded : IOException("Playback sample buffer exceeded its byte limit")

@OptIn(UnstableApi::class)
internal class PlaybackLoadControl(
    val budget: PlaybackBufferBudget,
    private val pool: DefaultAllocator = DefaultAllocator(true,C.DEFAULT_BUFFER_SEGMENT_SIZE),
) : DefaultLoadControl(
    pool,
    // Media3 takes streaming and local values in pairs.
    if (budget.constrained) 15_000 else 20_000, DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS,
    if (budget.constrained) 35_000 else DEFAULT_MAX_BUFFER_MS, DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS,
    DEFAULT_BUFFER_FOR_PLAYBACK_MS, DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS,
    DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS, DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS,
    C.LENGTH_UNSET,
    false,false,0,false,
) {
    private val window = Timeline.Window()
    private val period = Timeline.Period()
    val allocatedBytes: Int get() = pool.totalBytesAllocated
    @Volatile var peakAllocatedBytes: Int = 0
        private set

    override fun getAllocator(playerId: PlayerId): Allocator {
        // Each engine has one player and uses no playlist preloading.
        val delegate = super.getAllocator(playerId)
        return object : Allocator by delegate {
            override fun allocate(): Allocation = synchronized(pool) {
                // A loader can append a batch between load-control callbacks. Reject before
                // allocating another block; the loader reports this as an ordinary load error.
                if (allocatedBytes > budget.emergencyBytes - pool.individualAllocationLength) {
                    throw PlaybackBufferLimitExceeded()
                }
                delegate.allocate().also { peakAllocatedBytes = maxOf(peakAllocatedBytes,allocatedBytes) }
            }

            override fun release(allocation: Allocation) = synchronized(pool) { delegate.release(allocation) }

            override fun release(allocationNode: Allocator.AllocationNode) =
                synchronized(pool) { delegate.release(allocationNode) }

            override fun trim() = synchronized(pool) { delegate.trim() }
        }
    }

    override fun calculateTargetBufferBytes(
        parameters: LoadControl.Parameters,
        trackSelections: Array<out ExoTrackSelection?>,
    ): Int = targetBytes(parameters)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        allocatedBytes < targetBytes(parameters) && super.shouldContinueLoading(parameters)

    private fun targetBytes(parameters: LoadControl.Parameters): Int {
        val timeline = parameters.timeline
        val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        val live = index != C.INDEX_UNSET &&
            timeline.getWindow(timeline.getPeriod(index,period).windowIndex,window).mediaItem.localConfiguration?.tag == true
        return budget.targetBytes(live)
    }
}

@OptIn(UnstableApi::class)
internal object PlaybackLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (loadErrorInfo.exception is PlaybackBufferLimitExceeded) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
}
