package me.lsong.mytv.playback.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.test.platform.app.InstrumentationRegistry
import me.lsong.mytv.app.playbackMemory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class PlaybackLoadControlTest {
    @Test fun stopsAtTheByteTargetWithShortOrInvalidBufferedDuration() {
        val budget = PlaybackBufferBudget(constrained = true,heapMiB = 160)
        val control = PlaybackLoadControl(budget)
        val player = PlayerId.UNSET
        control.onPrepared(player)
        val allocator = control.getAllocator(player)
        val live = parameters(live = true,bufferedUs = 0)
        control.onTracksSelected(live,TrackGroupArray.EMPTY,emptyArray())
        val blocks = List(budget.targetBytes(true) / allocator.individualAllocationLength) { allocator.allocate() }
        assertFalse(control.shouldContinueLoading(live))
        assertFalse(control.shouldContinueLoading(parameters(live = true,bufferedUs = C.TIME_UNSET)))
        val vod = parameters(live = false,bufferedUs = 0)
        control.onTracksSelected(vod,TrackGroupArray.EMPTY,emptyArray())
        assertTrue(control.shouldContinueLoading(vod))
        blocks.forEach(allocator::release)
        control.onStopped(player)
        assertEquals(0,control.allocatedBytes)
        control.onPrepared(player)
        control.onTracksSelected(live,TrackGroupArray.EMPTY,emptyArray())
        assertTrue(control.shouldContinueLoading(live))
        control.onReleased(player)
    }

    @Test fun oneExtractorBatchCannotOverrunTheEmergencyBudget() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val memory = instrumentation.targetContext.playbackMemory()
        val budget = PlaybackBufferBudget(constrained = true,heapMiB = memory.heapMiB)
        val control = PlaybackLoadControl(budget)
        val failed = CountDownLatch(1)
        var error: PlaybackException? = null
        lateinit var exoPlayer: ExoPlayer
        instrumentation.runOnMainSync {
            exoPlayer = ExoPlayer.Builder(instrumentation.targetContext).setLoadControl(control).build()
            exoPlayer.addListener(object : Player.Listener {
                override fun onPlayerError(playbackError: PlaybackException) {
                    error = playbackError
                    failed.countDown()
                }
            })
            val item = MediaItem.Builder().setUri("fixture:///unconsumed.ts").setTag(true).build()
            val source = ProgressiveMediaSource.Factory(
                { ByteArrayDataSource(byteArrayOf(1)) },
                ExtractorsFactory { arrayOf(OversizedBatch()) },
            ).setLoadErrorHandlingPolicy(PlaybackLoadErrorPolicy).createMediaSource(item)
            exoPlayer.setMediaSource(source)
            exoPlayer.prepare()
        }
        try {
            assertTrue("Sample allocation error was not delivered",failed.await(10,TimeUnit.SECONDS))
            val causes = generateSequence<Throwable>(error) { it.cause }.toList()
            assertTrue("Expected a sample buffer limit error, got $causes",causes.any { it is PlaybackBufferLimitExceeded })
            assertEquals(budget.emergencyBytes,control.peakAllocatedBytes)
        } finally {
            instrumentation.runOnMainSync { exoPlayer.release() }
        }
        assertEquals(0,control.allocatedBytes)
    }

    private fun parameters(live: Boolean,bufferedUs: Long): LoadControl.Parameters {
        val media = MediaItem.Builder().setUri("fixture:///stream.ts").setTag(live).build()
        val timeline = SinglePeriodTimeline(120_000_000,true,false,false,null,media)
        return LoadControl.Parameters(PlayerId.UNSET,timeline,MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0)),
            0,bufferedUs,1f,true,false,C.TIME_UNSET,C.TIME_UNSET)
    }

    private class OversizedBatch : Extractor {
        private lateinit var output: ExtractorOutput
        override fun sniff(input: ExtractorInput) = true
        override fun init(output: ExtractorOutput) { this.output = output }
        override fun seek(position: Long,timeUs: Long) = Unit
        override fun release() = Unit
        override fun read(input: ExtractorInput,seekPosition: PositionHolder): Int {
            // No timestamp or complete sample is published while one read emits many blocks.
            val video = output.track(0,C.TRACK_TYPE_VIDEO)
            val block = ParsableByteArray(ByteArray(C.DEFAULT_BUFFER_SEGMENT_SIZE))
            repeat(1024) {
                block.position = 0
                video.sampleData(block,block.limit())
            }
            return Extractor.RESULT_END_OF_INPUT
        }
    }
}
