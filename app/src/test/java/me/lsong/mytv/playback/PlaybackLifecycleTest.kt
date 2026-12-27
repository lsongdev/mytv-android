package me.lsong.mytv.playback

import android.view.SurfaceView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import me.lsong.mytv.domain.playback.PlaybackRequest
import org.junit.Assert.*
import org.junit.Test

class PlaybackLifecycleTest {
    private class Engine(scope: CoroutineScope) : PlayerEngine(scope) {
        var stops = 0
        var releases = 0
        val requests = mutableListOf<PlaybackRequest>()
        var plays = 0
        override var positionMs = 0L
        override var durationMs = 0L

        override fun prepare(request: PlaybackRequest) { requests += request }
        override fun stop() { super.stop(); stops++; positionMs = 0; durationMs = 0 }
        override fun release() { super.release(); releases++ }
        override fun play() { plays++ }
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun setVideoSurfaceView(surfaceView: SurfaceView) {}
        fun ready() = triggerReady()
        fun fail() = triggerError(PlaybackException.UNSUPPORTED_TYPE)
    }

    @Test fun pausedVodReloadsTheSameLineAndPositionOnceWhenReturning() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val engine = Engine(scope)
        val state = PlaybackState(engine)
        try {
            state.initialize()
            val request = PlaybackRequest("https://example.invalid/movie",mapOf("Referer" to "https://example.invalid"),"video/mp4")
            state.prepare(request)
            state.setSpeed(1.5f)
            engine.positionMs = 42_000
            engine.durationMs = 120_000
            engine.ready()
            state.pause()
            state.onHostStopped()
            state.onHostStopped()
            engine.fail()
            assertEquals(1,engine.stops)
            assertEquals(0,engine.releases)
            assertEquals(42_000L,state.positionMs)
            assertEquals(120_000L,state.durationMs)
            assertNull(state.error)
            assertFalse(state.isForeground)
            state.onHostResumed()
            state.onHostResumed()
            assertEquals(listOf(request,request.copy(startPositionMs = 42_000,playWhenReady = false)),engine.requests)
            assertTrue(state.isPaused)
            assertEquals(1,engine.plays)
            assertEquals(1.5f,engine.speed)
            state.release()
            state.release()
            assertEquals(1,engine.releases)
        } finally { state.release(); scope.cancel() }
    }

    @Test fun preparesLatestDeferredRequestAndReturnsLiveToTheEdge() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val engine = Engine(scope)
        val state = PlaybackState(engine,initiallyForeground = false)
        try {
            state.initialize()
            val live = PlaybackRequest("https://example.invalid/live",live = true)
            state.prepare(PlaybackRequest("https://example.invalid/obsolete"))
            state.prepare(live)
            assertTrue(engine.requests.isEmpty())
            state.onHostResumed()
            engine.positionMs = 126_000
            engine.ready()
            state.onHostStopped()
            assertEquals(0L,state.positionMs)
            assertFalse(state.isPaused)
            state.onHostResumed()
            assertEquals(listOf(live,live),engine.requests)
            assertEquals(2,engine.plays)
        } finally { state.release(); scope.cancel() }
    }
}
